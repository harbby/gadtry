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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

/**
 * Handle of a running child vm.
 * <p>
 * Backpressure: the child's stdout/stderr pipes are only drained while {@link #call()} (or
 * {@link #toCompletableFuture()}) is running. Until then the child blocks as soon as an OS pipe
 * buffer is full (about 64KB on Linux), e.g. on heavy console output or a large result.
 * This is intentional, a child is never consumed behind the caller's back.
 * Use {@code VmBuilder.redirectOutputToNull()} to discard console output if the result is collected late.
 * <p>
 * The result can be consumed only once: use either {@code call} or {@code toCompletableFuture}.
 * The child process is destroyed when the call returns.
 */
public interface VmPromise<R>
        extends Promise<R>
{
    R call()
            throws JVMException, InterruptedException;

    R call(long timeout, TimeUnit timeUnit)
            throws JVMException, InterruptedException;

    long pid();

    boolean isAlive();

    void cancel();

    /**
     * Waits for the result on a new daemon thread. Cancelling the future destroys the child vm.
     */
    default CompletableFuture<R> toCompletableFuture()
    {
        return toCompletableFuture(runnable -> {
            Thread thread = new Thread(runnable, "gadtry-vm-promise");
            thread.setDaemon(true);
            thread.start();
        });
    }

    /**
     * Waits for the result on {@code executor}, which blocks one of its threads until the child exits.
     * Cancelling the future destroys the child vm.
     */
    default CompletableFuture<R> toCompletableFuture(Executor executor)
    {
        requireNonNull(executor, "executor is null");
        CompletableFuture<R> future = new CompletableFuture<>();
        future.whenComplete((value, error) -> {
            if (future.isCancelled()) {
                cancel();
            }
        });
        try {
            executor.execute(() -> {
                try {
                    future.complete(call());
                }
                catch (Throwable e) {
                    future.completeExceptionally(e);
                }
            });
        }
        catch (RuntimeException e) {
            cancel();
            future.completeExceptionally(e);
        }
        return future;
    }

    default <E> VmPromise<E> map(Function<R, E> map)
    {
        requireNonNull(map, "func is null");
        return new VmPromise<E>()
        {
            @Override
            public long pid()
            {
                return VmPromise.this.pid();
            }

            @Override
            public boolean isAlive()
            {
                return VmPromise.this.isAlive();
            }

            @Override
            public E call()
                    throws InterruptedException
            {
                return map.apply(VmPromise.this.call());
            }

            @Override
            public E call(long timeout, TimeUnit timeUnit)
                    throws JVMException, InterruptedException
            {
                return map.apply(VmPromise.this.call(timeout, timeUnit));
            }

            @Override
            public void cancel()
            {
                VmPromise.this.cancel();
            }
        };
    }
}
