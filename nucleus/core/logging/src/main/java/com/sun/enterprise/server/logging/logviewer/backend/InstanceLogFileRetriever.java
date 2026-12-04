/*
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS HEADER.
 *
 * Copyright (c) 2026 Payara Foundation and/or its affiliates. All rights reserved.
 *
 * The contents of this file are subject to the terms of either the GNU
 * General Public License Version 2 only ("GPL") or the Common Development
 * and Distribution License("CDDL") (collectively, the "License").  You
 * may not use this file except in compliance with the License.  You can
 * obtain a copy of the License at
 * https://github.com/payara/Payara/blob/main/LICENSE.txt
 * See the License for the specific
 * language governing permissions and limitations under the License.
 *
 * When distributing the software, include this License Header Notice in each
 * file and include the License file at legal/OPEN-SOURCE-LICENSE.txt.
 *
 * GPL Classpath Exception:
 * The Payara Foundation designates this particular file as subject to the "Classpath"
 * exception as provided by the Payara Foundation in the GPL Version 2 section of the License
 * file that accompanied this code.
 *
 * Modifications:
 * If applicable, add the following below the License Header, with the fields
 * enclosed by brackets [] replaced by your own identifying information:
 * "Portions Copyright [year] [name of copyright owner]"
 *
 * Contributor(s):
 * If you wish your version of this file to be governed by only the CDDL or
 * only the GPL Version 2, indicate your decision by adding "[Contributor]
 * elects to include this software in this distribution under the [CDDL or GPL
 * Version 2] license."  If you don't indicate a single choice of license, a
 * recipient has the option to distribute your version of this file under
 * either the CDDL, the GPL Version 2 or to extend the choice of license to
 * its licensees as provided above.  However, if you add GPL Version 2 code
 * and therefore, elected the GPL Version 2 license, then the option applies
 * only if the new code is made subject to such option by the copyright
 * holder.
 */
package com.sun.enterprise.server.logging.logviewer.backend;

import com.sun.enterprise.admin.remote.ServerRemoteRestAdminCommand;
import com.sun.enterprise.config.serverbeans.Server;
import com.sun.enterprise.server.logging.LogFacade;
import org.glassfish.api.admin.ParameterMap;
import org.glassfish.hk2.api.ServiceLocator;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Retrieves the current log file of an instance that the DAS cannot read over
 * SSH (DOCKER and TEMP nodes) by running the {@code _get-log-file} command on
 * the instance itself.
 * <p>
 * The file is downloaded into a fresh directory that the payload cannot escape
 * and then moved into the instance's directory under the DAS logs directory, so
 * readers never see a partially written file. Results, including failures, are
 * kept for {@link #CACHE_TTL_MILLIS} so that the raw log viewer, which polls
 * every second, does not transfer the whole file on every request.
 */
class InstanceLogFileRetriever {

    static final long CACHE_TTL_MILLIS = 5_000;

    private static final String GET_LOG_FILE_COMMAND = "_get-log-file";
    private static final String DOWNLOAD_DIRECTORY_PREFIX = ".download-";

    /**
     * Runs {@code _get-log-file} on the given instance, storing the returned
     * file in the given directory.
     */
    interface CommandExecutor {
        void execute(ServiceLocator habitat, Server server, File outputDirectory, Logger logger) throws Exception;
    }

    private static final class CachedResult {
        private long retrievedAt;
        private File file;
        private RuntimeException failure;
    }

    private final CommandExecutor executor;
    private final LongSupplier clock;
    private final Map<String, CachedResult> cache = new ConcurrentHashMap<>();

    InstanceLogFileRetriever() {
        this(InstanceLogFileRetriever::runGetLogFile, System::currentTimeMillis);
    }

    InstanceLogFileRetriever(CommandExecutor executor, LongSupplier clock) {
        this.executor = executor;
        this.clock = clock;
    }

    File retrieve(ServiceLocator habitat, Server server, String nodeType, File instanceLogDirectory, Logger logger) {
        CachedResult cached = cache.computeIfAbsent(server.getName(), name -> new CachedResult());
        synchronized (cached) {
            long now = clock.getAsLong();
            if (now - cached.retrievedAt < CACHE_TTL_MILLIS) {
                if (cached.failure != null) {
                    throw cached.failure;
                }
                if (cached.file != null && cached.file.isFile()) {
                    return cached.file;
                }
            }
            cached.retrievedAt = now;
            try {
                cached.file = download(habitat, server, instanceLogDirectory, logger);
                cached.failure = null;
                return cached.file;
            } catch (Exception e) {
                logger.log(Level.FINE, "Unable to retrieve the log of instance " + server.getName(), e);
                cached.file = null;
                cached.failure = new InstanceLogUnavailableException(server.getName(), nodeType, e);
                throw cached.failure;
            }
        }
    }

    private File download(ServiceLocator habitat, Server server, File instanceLogDirectory, Logger logger)
            throws Exception {
        Files.createDirectories(instanceLogDirectory.toPath());
        Path downloadDirectory = Files.createTempDirectory(instanceLogDirectory.toPath(), DOWNLOAD_DIRECTORY_PREFIX);
        try {
            executor.execute(habitat, server, downloadDirectory.toFile(), logger);
            Path downloaded = singleLogFile(downloadDirectory);
            Path target = instanceLogDirectory.toPath().resolve(downloaded.getFileName().toString());
            try {
                Files.move(downloaded, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(downloaded, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target.toFile();
        } finally {
            deleteRecursively(downloadDirectory);
        }
    }

    /**
     * The instance is expected to return exactly one regular file with a plain
     * log file name. Anything else is rejected.
     */
    private static Path singleLogFile(Path downloadDirectory) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(downloadDirectory)) {
            for (Path entry : stream) {
                entries.add(entry);
            }
        }
        if (entries.size() != 1) {
            throw new IOException("Expected one log file from the instance but received " + entries.size());
        }
        Path entry = entries.get(0);
        String name = entry.getFileName().toString();
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                || LogFilter.sanitizeLogFileName(name) == null
                || name.startsWith(DOWNLOAD_DIRECTORY_PREFIX)) {
            throw new IOException("Rejected log file " + name + " returned by the instance");
        }
        return entry;
    }

    private static void deleteRecursively(Path path) {
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
                    for (Path entry : stream) {
                        deleteRecursively(entry);
                    }
                }
            }
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LogFacade.LOGGING_LOGGER.log(Level.FINE, "Unable to delete " + path, e);
        }
    }

    private static void runGetLogFile(ServiceLocator habitat, Server server, File outputDirectory, Logger logger)
            throws Exception {
        ServerRemoteRestAdminCommand command = new ServerRemoteRestAdminCommand(habitat, GET_LOG_FILE_COMMAND,
                server.getAdminHost(), server.getAdminPort(), false, "admin", null, logger);
        command.setFileOutputDirectory(outputDirectory);
        command.setConfineFileOutput(true);
        command.executeCommand(new ParameterMap());
    }
}
