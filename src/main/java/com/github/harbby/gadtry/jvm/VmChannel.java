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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * Carries the task result from the child vm to the parent: status(1) | payload.
 * <p>
 * Java 17+: a Unix domain socket ({@code UdsVmChannel} in src/main/java17+), so the child's stdout and stderr
 * are both plain console output. The child must run on the same JDK as the parent.
 * <p>
 * Java 8: the child's stdout, System.out is redirected to stderr in the child.
 * Output written to stdout by the JVM itself or native code is not supported on this path.
 */
abstract class VmChannel
        implements Closeable
{
    static final byte SUCCESS = '0';
    static final byte FAILURE = '1';

    /**
     * Extra main args for the child vm, see {@link ForkVmProcess#runMain(String[])}.
     */
    abstract List<String> childArgs();

    abstract boolean usesStdout();

    /**
     * Blocks until the child has sent its result, returns an empty array if it exited without one.
     */
    abstract byte[] readResult(Process process)
            throws IOException;

    @Override
    public void close() {}

    static VmChannel open()
    {
        if (Platform.getJavaVersion() >= 17) {
            try {
                return (VmChannel) Class.forName(VmChannel.class.getPackage().getName() + ".UdsVmChannel")
                        .getDeclaredConstructor()
                        .newInstance();
            }
            catch (ReflectiveOperationException | LinkageError e) {
                // built without src/main/java17+, or the socket can not be bound (e.g. read-only tmpdir)
            }
        }
        return new StdoutChannel();
    }

    private static final class StdoutChannel
            extends VmChannel
    {
        @Override
        List<String> childArgs()
        {
            return Collections.emptyList();
        }

        @Override
        boolean usesStdout()
        {
            return true;
        }

        @Override
        byte[] readResult(Process process)
                throws IOException
        {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            VmPromiseImpl.pump(process.getInputStream(), result);
            return result.toByteArray();
        }
    }
}
