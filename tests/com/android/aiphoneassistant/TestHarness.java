/*
 * Minimal zero-dependency test harness for pure-JVM unit tests.
 *
 * The repo intentionally has no JUnit dependency and no Gradle test runner, so
 * tests are plain Java classes in this package whose public no-arg methods are
 * annotated with {@link Test}. {@code tools/run-tests.sh} compiles them and runs
 * this class with the directory containing the compiled *Test classes:
 *
 *   java -cp <test-classes>:<prod-classes>:<shim-classes>:<org.json> \
 *       com.android.aiphoneassistant.TestHarness <test-classes-dir>
 *
 * Every test method gets a fresh test-class instance, is printed as PASS/FAIL,
 * and the process exits non-zero when any test fails (or none ran).
 */
package com.android.aiphoneassistant;

import java.io.File;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class TestHarness {

    /** Marks a public no-argument test method. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Test {
    }

    private TestHarness() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: TestHarness <test-classes-dir>");
            System.exit(2);
        }
        File testDir = new File(args[0]);
        List<Class<?>> classes = discover(testDir);
        if (classes.isEmpty()) {
            System.err.println("No *Test classes found in " + testDir.getAbsolutePath());
            System.exit(2);
        }

        int passed = 0;
        int failed = 0;
        List<String> failures = new ArrayList<>();
        for (Class<?> cls : classes) {
            List<Method> methods = new ArrayList<>();
            for (Method m : cls.getDeclaredMethods()) {
                if (m.isAnnotationPresent(Test.class)) {
                    if (!Modifier.isPublic(m.getModifiers()) || m.getParameterCount() != 0) {
                        throw new IllegalStateException("@Test method must be public and take no"
                                + " arguments: " + cls.getName() + "." + m.getName());
                    }
                    methods.add(m);
                }
            }
            methods.sort(Comparator.comparing(Method::getName));
            for (Method m : methods) {
                String name = cls.getSimpleName() + "." + m.getName();
                try {
                    Object instance = cls.getDeclaredConstructor().newInstance();
                    m.invoke(instance);
                    passed++;
                    System.out.println("PASS  " + name);
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    failed++;
                    failures.add(name + ": " + cause);
                    System.out.println("FAIL  " + name + ": " + cause);
                    cause.printStackTrace(System.out);
                } catch (Throwable t) {
                    failed++;
                    failures.add(name + ": " + t);
                    System.out.println("FAIL  " + name + ": " + t);
                    t.printStackTrace(System.out);
                }
            }
        }

        System.out.println();
        System.out.println("Tests: " + (passed + failed) + ", passed: " + passed
                + ", failed: " + failed);
        if (failed > 0) {
            System.out.println("Failures:");
            for (String f : failures) {
                System.out.println("  - " + f);
            }
            System.exit(1);
        }
        if (passed == 0) {
            System.err.println("No @Test methods were run");
            System.exit(2);
        }
    }

    private static List<Class<?>> discover(File dir) throws Exception {
        List<String> names = new ArrayList<>();
        collect(dir, dir, names);
        names.sort(String::compareTo);
        List<Class<?>> classes = new ArrayList<>();
        for (String name : names) {
            classes.add(Class.forName(name));
        }
        return classes;
    }

    private static void collect(File root, File dir, List<String> names) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            if (f.isDirectory()) {
                collect(root, f, names);
            } else if (f.getName().endsWith("Test.class")) {
                String rel = f.getAbsolutePath()
                        .substring(root.getAbsolutePath().length() + 1,
                                f.getAbsolutePath().length() - ".class".length());
                names.add(rel.replace(File.separatorChar, '.'));
            }
        }
    }

    // ------------------------------------------------------------------
    // Assertions
    // ------------------------------------------------------------------

    public static void checkTrue(String name, boolean actual) {
        if (!actual) {
            throw new AssertionError(name + ": expected true");
        }
    }

    public static void checkFalse(String name, boolean actual) {
        if (actual) {
            throw new AssertionError(name + ": expected false");
        }
    }

    public static void checkNull(String name, Object actual) {
        if (actual != null) {
            throw new AssertionError(name + ": expected null but was <" + actual + ">");
        }
    }

    public static void checkNotNull(String name, Object actual) {
        if (actual == null) {
            throw new AssertionError(name + ": expected non-null");
        }
    }

    public static void checkEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(name + ": expected <" + expected + "> but was <"
                    + actual + ">");
        }
    }
}
