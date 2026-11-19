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
import com.github.harbby.gadtry.base.Strings;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.github.harbby.gadtry.base.Platform.isWindows;
import static java.util.Objects.requireNonNull;

public class JVMLauncherImpl<R>
        implements JVMLauncher<R>
{
    private final VmCallable<R> task;
    private final Collection<URL> userJars;
    private final Consumer<String> consoleHandler;
    private final boolean ignoreClasspath;
    private final List<String> otherVmOps;
    private final Map<String, String> environment;
    private final ClassLoader classLoader;
    private final File workDirectory;
    private final String taskProcessName;
    private final File javaCmd;
    private final long timeoutNanos;
    private final boolean autoExit;
    private final boolean redirectOutputToNull;

    public JVMLauncherImpl(VmCallable<R> task,
            Consumer<String> consoleHandler,
            Collection<URL> userJars,
            boolean ignoreClasspath,
            List<String> otherVmOps,
            Map<String, String> environment,
            ClassLoader classLoader,
            File workDirectory,
            String taskProcessName,
            File javaCmd,
            long timeoutNanos,
            boolean autoExit,
            boolean redirectOutputToNull)
    {
        this.task = task;
        this.userJars = userJars;
        this.consoleHandler = consoleHandler;
        this.ignoreClasspath = ignoreClasspath;
        this.otherVmOps = otherVmOps;
        this.environment = environment;
        this.classLoader = classLoader;
        this.workDirectory = workDirectory;
        this.taskProcessName = taskProcessName;
        this.javaCmd = javaCmd;
        this.timeoutNanos = timeoutNanos;
        this.autoExit = autoExit;
        this.redirectOutputToNull = redirectOutputToNull;
    }

    @Override
    public R startAndGet()
            throws JVMException, InterruptedException
    {
        return startAndGet(this.task);
    }

    @Override
    public VmPromise<R> start(VmCallable<R> task)
            throws JVMException
    {
        requireNonNull(task, "Fork VM Task is null");
        try {
            byte[] bytes = Serializables.serialize(task);
            return this.startAndGetByte(bytes);
        }
        catch (IOException e) {
            throw new JVMException(e);
        }
    }

    @Override
    public VmPromise<R> start()
            throws JVMException
    {
        return this.start(this.task);
    }

    @Override
    public R startAndGet(VmCallable<R> task)
            throws JVMException, InterruptedException
    {
        return this.start(task).call(timeoutNanos, TimeUnit.NANOSECONDS);
    }

    private static final File NULL_FILE = new File(isWindows() ? "NUL" : "/dev/null");
    private static final ProcessBuilder.Redirect DISCARD = ProcessBuilder.Redirect.to(NULL_FILE);

    private VmPromise<R> startAndGetByte(byte[] task)
            throws IOException
    {
        VmChannel channel = VmChannel.open();
        try {
            ProcessBuilder builder = new ProcessBuilder(buildMainArg(otherVmOps, channel))
                    .redirectErrorStream(false);
            if (workDirectory != null && workDirectory.exists() && workDirectory.isDirectory()) {
                builder.directory(workDirectory);
            }
            if (redirectOutputToNull) {
                builder.redirectError(DISCARD);
                if (!channel.usesStdout()) {
                    builder.redirectOutput(DISCARD);
                }
            }

            builder.environment().putAll(environment);
            Process process = builder.start();
            try {
                OutputStream os = process.getOutputStream();
                os.write(task);
                os.flush();
            }
            catch (IOException e) {
                // child vm exited, the promise reports its exit code and output
            }
            return new VmPromiseImpl<>(process, consoleHandler, classLoader, timeoutNanos, channel);
        }
        catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    private static String toPath(URL url)
    {
        try {
            return new File(url.toURI()).getPath();
        }
        catch (URISyntaxException | IllegalArgumentException e) {
            return url.getPath();
        }
    }

    private String getUserAddClasspath()
    {
        return userJars.stream()
                .map(JVMLauncherImpl::toPath)
                .collect(Collectors.joining(File.pathSeparator));
    }

    private List<String> buildMainArg(List<String> otherVmOps, VmChannel channel)
    {
        List<String> ops = new ArrayList<>();
        ops.add(javaCmd.toString());
        if (channel.usesStdout()) {
            // keep HotSpot output (-verbose:gc/class, -XX:+PrintGCDetails on Java 8) off the stdout result channel,
            // added before the user options so it can still be overridden
            ops.add("-XX:+DisplayVMOutputToStderr");
        }
        ops.addAll(otherVmOps);

        String classpath = getUserAddClasspath();
        classpath = ignoreClasspath ? classpath : String.join(File.pathSeparator, System.getProperty("java.class.path"), classpath);
        //ops.add("-classpath");
        //ops.add(classpath);
        environment.put("CLASSPATH", classpath);

        String javaLibPath = System.getProperty("java.library.path");
        if (javaLibPath != null) {
            ops.add("-Djava.library.path=" + javaLibPath);
        }

        URL url = this.getClass().getProtectionDomain().getCodeSource().getLocation();
        if (!url.getPath().endsWith(".jar")) {
            url = requireNonNull(ClassLoader.getSystemClassLoader().getResource("./agent.jar"), "not found resource ./agent.jar");
        }
        Class<?> processClass = JVMLauncher.class;
        if (Strings.isNotBlank(taskProcessName)) {
            ops.add(String.format("-javaagent:%s=%s:%s", toPath(url), processClass.getName(), taskProcessName));
            ops.add(processClass.getPackage().getName() + "." + taskProcessName);
        }
        else {
            ops.add(processClass.getName());
        }
        // args
        ops.add(String.valueOf(autoExit));
        ops.addAll(channel.childArgs());
        return ops;
    }
}
