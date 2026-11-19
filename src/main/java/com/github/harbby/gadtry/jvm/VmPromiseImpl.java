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

import com.github.harbby.gadtry.base.Platform;
import com.github.harbby.gadtry.base.Serializables;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;

public class VmPromiseImpl<T>
        implements VmPromise<T>
{
    private static final Object EOF = new Object();

    private final Process process;
    private final Consumer<String> consoleHandler;
    private final ClassLoader classLoader;
    private final long timeoutNanos;
    private final VmChannel channel;

    VmPromiseImpl(Process process, Consumer<String> consoleHandler, ClassLoader classLoader, long timeoutNanos, VmChannel channel)
    {
        this.process = process;
        this.consoleHandler = consoleHandler;
        this.classLoader = classLoader;
        this.timeoutNanos = timeoutNanos;
        this.channel = channel;
    }

    @Override
    public T call(long timeout, TimeUnit timeUnit)
            throws JVMException, InterruptedException
    {
        return this.call0(timeUnit.toNanos(timeout));
    }

    /**
     * Console output and the result are read by daemon threads and the caller thread only consumes the queue,
     * so consoleHandler runs on the caller thread and the timeout never waits for a line end.
     * Readers start here (not at launch) so a child that is never awaited still blocks on a full pipe.
     */
    private T call0(long nanos)
            throws JVMException, InterruptedException
    {
        long deadline = System.nanoTime() + nanos;
        BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        int sources = 2;
        startReader("gadtry-vm-stderr", queue, () -> pumpLines(process.getErrorStream(), queue));
        if (!channel.usesStdout()) {
            startReader("gadtry-vm-stdout", queue, () -> pumpLines(process.getInputStream(), queue));
            sources++;
        }
        startReader("gadtry-vm-result", queue, () -> queue.add(new Result(channel.readResult(process))));
        try {
            Result result = null;
            int finished = 0;
            while (finished < sources) {
                Object item;
                if (nanos > 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        throw new JVMTimeoutException("child vm timeout");
                    }
                    item = queue.poll(remaining, TimeUnit.NANOSECONDS);
                    if (item == null) {
                        continue;
                    }
                }
                else {
                    item = queue.take();
                }

                if (item instanceof String) {
                    consoleHandler.accept((String) item);
                }
                else if (item instanceof Result) {
                    result = (Result) item;
                }
                else if (item instanceof IOException) {
                    throw new JVMException("child jvm exec failed", (IOException) item);
                }
                else {
                    finished++;
                }
            }
            return decodeResult(result == null ? null : result.bytes);
        }
        catch (IOException e) {
            throw new JVMException("child jvm exec failed", e);
        }
        catch (ClassNotFoundException e) {
            throw new JVMException("child result decoder failed", e);
        }
        finally {
            process.destroy();
            channel.close();
        }
    }

    private static void startReader(String name, BlockingQueue<Object> queue, IoTask task)
    {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            }
            catch (IOException e) {
                queue.add(e);
            }
            finally {
                queue.add(EOF);
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static void pumpLines(InputStream in, BlockingQueue<Object> queue)
            throws IOException
    {
        try (LineSink sink = new LineSink(queue)) {
            pump(in, sink);
        }
    }

    static void pump(InputStream in, OutputStream out)
            throws IOException
    {
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
    }

    @Override
    public T call()
            throws InterruptedException
    {
        return this.call0(timeoutNanos);
    }

    @Override
    public long pid()
    {
        return Platform.getProcessPid(process);
    }

    @Override
    public boolean isAlive()
    {
        return process.isAlive();
    }

    @Override
    public void cancel()
    {
        process.destroy();
        channel.close();
    }

    private T decodeResult(byte[] bytes)
            throws IOException, ClassNotFoundException, InterruptedException
    {
        if (bytes == null || bytes.length == 0) {
            throw new JVMException("child process abnormal exit, exit code " + process.waitFor());
        }
        switch (bytes[0]) {
            case VmChannel.SUCCESS:
                return Serializables.byteToObject(new ByteArrayInputStream(bytes, 1, bytes.length - 1), classLoader);
            case VmChannel.FAILURE:
                throw new JVMException(new String(bytes, 1, bytes.length - 1, UTF_8));
            default:
                throw new JVMException("child process unknown error");
        }
    }

    private interface IoTask
    {
        void run()
                throws IOException;
    }

    private static final class Result
    {
        private final byte[] bytes;

        private Result(byte[] bytes)
        {
            this.bytes = bytes;
        }
    }

    /**
     * Splits UTF-8 bytes into lines, a trailing partial line is emitted on close.
     */
    private static final class LineSink
            extends OutputStream
    {
        private final BlockingQueue<Object> queue;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();

        private LineSink(BlockingQueue<Object> queue)
        {
            this.queue = queue;
        }

        @Override
        public void write(int b)
        {
            if (b == '\n') {
                emit();
            }
            else {
                line.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len)
        {
            int start = off;
            int end = off + len;
            for (int i = off; i < end; i++) {
                if (b[i] == '\n') {
                    line.write(b, start, i - start);
                    emit();
                    start = i + 1;
                }
            }
            line.write(b, start, end - start);
        }

        private void emit()
        {
            byte[] bytes = line.toByteArray();
            int len = bytes.length;
            if (len > 0 && bytes[len - 1] == '\r') {
                len--;
            }
            queue.add(new String(bytes, 0, len, UTF_8));
            line.reset();
        }

        @Override
        public void close()
        {
            if (line.size() > 0) {
                emit();
            }
        }
    }
}
