/*
 * Copyright (C) 2018 The GadTry Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.harbby.gadtry.jvm;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Java 17+ result channel over a Unix domain socket (JEP 380), loaded by {@link VmChannel#open()}.
 */
final class UdsVmChannel
        extends VmChannel
{
    private final Path path;
    private final ServerSocketChannel server;
    private volatile SocketChannel client;

    UdsVmChannel()
            throws IOException
    {
        // keep the path short, sun_path is limited to about 104 bytes (macOS tmpdir is long)
        String name = "gadtry-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) + ".sock";
        this.path = Paths.get(System.getProperty("java.io.tmpdir"), name);
        this.server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            server.bind(UnixDomainSocketAddress.of(path));
        }
        catch (IOException | RuntimeException e) {
            server.close();
            throw e;
        }
    }

    /**
     * Child side, called by {@link ForkVmProcess} through reflection.
     */
    static OutputStream connect(String path)
            throws IOException
    {
        return Channels.newOutputStream(SocketChannel.open(UnixDomainSocketAddress.of(path)));
    }

    @Override
    List<String> childArgs()
    {
        return Collections.singletonList(path.toString());
    }

    @Override
    boolean usesStdout()
    {
        return false;
    }

    @Override
    byte[] readResult(Process process)
            throws IOException
    {
        SocketChannel channel = accept(process);
        Files.deleteIfExists(path);
        if (channel == null) {
            return new byte[0];
        }
        client = channel;
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        VmPromiseImpl.pump(Channels.newInputStream(channel), result);
        return result.toByteArray();
    }

    /**
     * Returns null if the child exits without connecting (e.g. startup failure or System.exit in the task).
     */
    private SocketChannel accept(Process process)
            throws IOException
    {
        server.configureBlocking(false);
        try (Selector selector = Selector.open()) {
            server.register(selector, SelectionKey.OP_ACCEPT);
            while (true) {
                // checked before accept: a connection made before the child exited is still queued
                boolean alive = process.isAlive();
                SocketChannel channel = server.accept();
                if (channel != null) {
                    channel.configureBlocking(true);
                    return channel;
                }
                if (!alive) {
                    return null;
                }
                selector.select(100);
            }
        }
    }

    @Override
    public void close()
    {
        closeQuietly(client);
        closeQuietly(server);
        try {
            Files.deleteIfExists(path);
        }
        catch (IOException ignored) {
            // best effort
        }
    }

    private static void closeQuietly(Closeable closeable)
    {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        }
        catch (IOException ignored) {
            // best effort
        }
    }
}
