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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.enterprise.config.serverbeans.Server;
import org.glassfish.hk2.api.ServiceLocator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

public class InstanceLogFileRetrieverTest {

    private static final Logger LOGGER = Logger.getLogger("test");

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final AtomicInteger executions = new AtomicInteger();

    private static Server server(String name) {
        Server server = mock(Server.class);
        when(server.getName()).thenReturn(name);
        return server;
    }

    private InstanceLogFileRetriever retrieverWriting(String fileName, String content) {
        return new InstanceLogFileRetriever((habitat, server, outputDirectory, logger) -> {
            executions.incrementAndGet();
            Files.write(new File(outputDirectory, fileName).toPath(), content.getBytes(StandardCharsets.UTF_8));
        }, now::get);
    }

    private File retrieve(InstanceLogFileRetriever retriever, File instanceLogDirectory) {
        return retriever.retrieve(mock(ServiceLocator.class), server("dockerinst1"), "DOCKER", instanceLogDirectory, LOGGER);
    }

    @Test
    public void testDownloadedFileIsMovedIntoInstanceLogDirectory() throws IOException {
        File instanceLogDirectory = new File(temporaryFolder.getRoot(), "logs/dockerinst1");

        File logFile = retrieve(retrieverWriting("server.log", "instance log"), instanceLogDirectory);

        assertEquals(new File(instanceLogDirectory, "server.log"), logFile);
        assertEquals("instance log", new String(Files.readAllBytes(logFile.toPath()), StandardCharsets.UTF_8));
        // the temporary download directory has been removed
        assertArrayEquals(new String[]{"server.log"}, instanceLogDirectory.list());
    }

    @Test
    public void testResultIsCachedWithinTimeToLive() {
        File instanceLogDirectory = new File(temporaryFolder.getRoot(), "dockerinst1");
        InstanceLogFileRetriever retriever = retrieverWriting("server.log", "instance log");

        File first = retrieve(retriever, instanceLogDirectory);
        now.addAndGet(InstanceLogFileRetriever.CACHE_TTL_MILLIS - 1);
        File second = retrieve(retriever, instanceLogDirectory);

        assertSame(first, second);
        assertEquals(1, executions.get());

        now.addAndGet(1);
        retrieve(retriever, instanceLogDirectory);
        assertEquals(2, executions.get());
    }

    @Test
    public void testFailureIsReportedAndCached() {
        File instanceLogDirectory = new File(temporaryFolder.getRoot(), "dockerinst1");
        InstanceLogFileRetriever retriever = new InstanceLogFileRetriever((habitat, server, outputDirectory, logger) -> {
            executions.incrementAndGet();
            throw new ConnectException("Connection refused");
        }, now::get);

        InstanceLogUnavailableException exception = assertThrows(InstanceLogUnavailableException.class,
                () -> retrieve(retriever, instanceLogDirectory));
        assertTrue(exception.getMessage(), exception.getMessage().contains("dockerinst1"));
        assertTrue(exception.getMessage(), exception.getMessage().contains("DOCKER"));
        assertTrue(exception.getMessage(), exception.getMessage().contains("Connection refused"));

        assertThrows(InstanceLogUnavailableException.class, () -> retrieve(retriever, instanceLogDirectory));
        assertEquals(1, executions.get());
    }

    @Test
    public void testMoreThanOneReturnedFileIsRejected() {
        File instanceLogDirectory = new File(temporaryFolder.getRoot(), "dockerinst1");
        InstanceLogFileRetriever retriever = new InstanceLogFileRetriever((habitat, server, outputDirectory, logger) -> {
            Files.write(new File(outputDirectory, "server.log").toPath(), new byte[0]);
            Files.write(new File(outputDirectory, "other.log").toPath(), new byte[0]);
        }, now::get);

        assertThrows(InstanceLogUnavailableException.class, () -> retrieve(retriever, instanceLogDirectory));
        assertArrayEquals(new String[0], instanceLogDirectory.list());
    }

    @Test
    public void testReturnedDirectoryIsRejected() {
        File instanceLogDirectory = new File(temporaryFolder.getRoot(), "dockerinst1");
        InstanceLogFileRetriever retriever = new InstanceLogFileRetriever((habitat, server, outputDirectory, logger) -> {
            File nested = new File(outputDirectory, "nested");
            Files.createDirectories(nested.toPath());
            Files.write(new File(nested, "server.log").toPath(), new byte[0]);
        }, now::get);

        assertThrows(InstanceLogUnavailableException.class, () -> retrieve(retriever, instanceLogDirectory));
        assertArrayEquals(new String[0], instanceLogDirectory.list());
    }
}
