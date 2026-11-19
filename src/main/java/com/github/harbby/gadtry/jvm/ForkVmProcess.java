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

import com.github.harbby.gadtry.base.Serializables;
import com.github.harbby.gadtry.base.Throwables;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Child vm entry, see {@link VmChannel}. Must not depend on Platform (sun.misc.Unsafe).
 * <p>
 * args: autoExit [unix socket path]
 */
public final class ForkVmProcess
{
    private ForkVmProcess() {}

    public static void runMain(String[] args)
            throws Exception
    {
        boolean autoExit = Boolean.parseBoolean(args[0]);
        OutputStream channel = args.length > 1 ? connectSocket(args[1]) : redirectStdout();
        doMain(autoExit, channel);
    }

    private static OutputStream connectSocket(String path)
            throws Exception
    {
        System.setOut(utf8Console(FileDescriptor.out));
        System.setErr(utf8Console(FileDescriptor.err));
        Method connect = Class.forName(ForkVmProcess.class.getPackage().getName() + ".UdsVmChannel")
                .getDeclaredMethod("connect", String.class);
        return (OutputStream) connect.invoke(null, path);
    }

    /**
     * Java 8: stdout carries the result, System.out and System.err both go to stderr.
     */
    private static OutputStream redirectStdout()
            throws IOException
    {
        System.out.flush();
        PrintStream console = utf8Console(FileDescriptor.err);
        System.setOut(console);
        System.setErr(console);
        return new FileOutputStream(FileDescriptor.out);
    }

    private static PrintStream utf8Console(FileDescriptor fd)
            throws IOException
    {
        return new PrintStream(new FileOutputStream(fd), true, UTF_8.name());
    }

    private static void doMain(boolean autoExit, OutputStream channel)
    {
        try {
            Callable<?> task = Serializables.byteToObject(System.in, ClassLoader.getSystemClassLoader());
            if (autoExit) {
                Thread teakThread = new StdinListenerThread();
                teakThread.setName("StdinListenerThread");
                teakThread.setDaemon(true);
                teakThread.start();
            }
            Object value = task.call();
            byte[] result = Serializables.serialize(value);
            writeResult(channel, VmChannel.SUCCESS, result);
            System.exit(0);
        }
        catch (Throwable e) {
            byte[] err = Throwables.getStackTraceAsString(e).getBytes(UTF_8);
            try {
                writeResult(channel, VmChannel.FAILURE, err);
            }
            catch (IOException ioe) {
                e.printStackTrace();
            }
            System.exit(1);
        }
    }

    private static void writeResult(OutputStream channel, byte status, byte[] payload)
            throws IOException
    {
        try (OutputStream out = channel) {
            out.write(status);
            out.write(payload);
            out.flush();
        }
    }

    private static class StdinListenerThread
            extends Thread
    {
        private StdinListenerThread() {}

        @Override
        public void run()
        {
            try {
                while (System.in.read() != -1) {
                    // pass
                }
                // Parent exits.
                System.exit(2);
            }
            catch (IOException e) {
                // e.printStackTrace();
            }
        }
    }
}
