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

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Runs in the child vm before main, must not depend on Platform (sun.misc.Unsafe), see {@link ForkVmProcess}.
 */
public class JvmAgent
{
    private JvmAgent() {}

    public static void premain(String agentArgs, Instrumentation inst)
            throws Exception
    {
        String[] split = agentArgs.split(":");
        if (split.length != 2) {
            throw new IllegalStateException("-javaagent:agent.jar=oldClass:newClassName");
        }
        Class<?> oldMainClass = Class.forName(split[0]);
        String mainClass = (oldMainClass.getPackage().getName() + "." + split[1]).replace(".", "/");
        ClassReader classReader = new ClassReader(oldMainClass.getName());
        ClassWriter classWriter = new ClassWriter(classReader, 0);
        classReader.accept(new ClassModify(Opcodes.ASM9, classWriter, mainClass), ClassReader.SKIP_DEBUG);
        defineClass(oldMainClass, classWriter.toByteArray());
    }

    /**
     * Defines the class next to {@code buddyClass} (same package and loader).
     * Java 9+ uses Lookup.defineClass, Java 8 uses ClassLoader.defineClass; reflection keeps the Java 8 source level.
     */
    private static Class<?> defineClass(Class<?> buddyClass, byte[] byteCode)
            throws Exception
    {
        Method defineClass;
        Object target;
        Object[] args;
        try {
            Method privateLookupIn = MethodHandles.class.getMethod("privateLookupIn", Class.class, MethodHandles.Lookup.class);
            defineClass = MethodHandles.Lookup.class.getMethod("defineClass", byte[].class);
            target = privateLookupIn.invoke(null, buddyClass, MethodHandles.lookup());
            args = new Object[] {byteCode};
        }
        catch (NoSuchMethodException java8) {
            defineClass = ClassLoader.class.getDeclaredMethod("defineClass", String.class, byte[].class, int.class, int.class);
            defineClass.setAccessible(true);
            target = buddyClass.getClassLoader();
            args = new Object[] {null, byteCode, 0, byteCode.length};
        }
        try {
            return (Class<?>) defineClass.invoke(target, args);
        }
        catch (InvocationTargetException e) {
            Throwable cause = e.getTargetException();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }

    private static class ClassModify
            extends ClassVisitor
    {
        private final String mainClass;

        protected ClassModify(int api, ClassVisitor classVisitor, String mainClass)
        {
            super(api, classVisitor);
            this.mainClass = mainClass;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces)
        {
            super.visit(version, access, mainClass, signature, superName, interfaces);
        }
    }
}
