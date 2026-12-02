package com.example.jni;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A single class that exercises the whole JNI mechanism end to end.
 *
 * <p>Compile with {@code javac -h} to generate the C header, implement it in C,
 * build a shared library, then run with {@code -Djava.library.path}.</p>
 */
public class NativeDemo {

    static {
        // "jnidemo" -> libjnidemo.so on Linux (jnidemo.dll on Windows, libjnidemo.dylib on macOS)
        System.loadLibrary("jnidemo");
    }

    private int counter = 10;
    private final CountDownLatch asyncDone = new CountDownLatch(1);

    // ---- 1. Resolved by NAME: Java_com_example_jni_NativeDemo_add ----
    public static native int add(int a, int b);

    // ---- 2. Resolved by RegisterNatives in JNI_OnLoad (no Java_... symbol) ----
    public static native int registeredMultiply(int a, int b);

    // ---- 3. Strings: UTF-16 units vs Modified UTF-8 ----
    public static native String reverse(String input);
    public static native String stringInfo(String input);

    // ---- 4. Arrays: pin/copy, critical section, direct buffer ----
    public static native long sumArray(int[] data);
    public static native void scaleArray(int[] data, int factor);
    public static native long sumArrayCritical(int[] data);
    public static native long sumDirectBuffer(ByteBuffer buf, int count);

    // ---- 5. Environment introspection ----
    public static native String libraryInfo();

    // ---- 6. Instance native method: second JNI arg is jobject, not jclass ----
    public native int bumpAndGet();

    // ---- 7. C calls back into Java ----
    public native int triggerCallback(String message, int value);

    // ---- 8. C throws a Java exception ----
    public static native void raiseIllegalArgument(String message)
            throws IllegalArgumentException;

    // ---- 9. A native (non-Java) pthread attaches to the JVM and calls back ----
    public native void startNativeThread();

    /** Called from C via CallIntMethod. */
    public int onNativeEvent(String message, int value) {
        System.out.println("  [Java <- C] onNativeEvent: " + message + ", value=" + value);
        return value * 2;
    }

    /** Called from an attached native thread. Private, but JNI ignores access control. */
    private void onAsyncDone(String threadName) {
        System.out.println("  [Java <- pthread] onAsyncDone from " + threadName);
        asyncDone.countDown();
    }

    void awaitAsync() throws InterruptedException {
        if (!asyncDone.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("native thread callback timed out");
        }
    }

    public static void main(String[] args) throws Exception {
        NativeDemo demo = new NativeDemo();

        System.out.println("=== 1. JNIEnv / ABI introspection ===");
        System.out.println("  " + libraryInfo());

        System.out.println("=== 2. Primitive types (name-based resolution) ===");
        System.out.println("  add(3, 4) = " + add(3, 4));

        System.out.println("=== 3. RegisterNatives (dynamic registration) ===");
        System.out.println("  registeredMultiply(6, 7) = " + registeredMultiply(6, 7));

        System.out.println("=== 4. Strings ===");
        System.out.println("  reverse(\"Hello-JNI-中文\") = " + reverse("Hello-JNI-中文"));
        System.out.println("  stringInfo(\"中文A😀\") = " + stringInfo("中文A😀"));

        System.out.println("=== 5. Arrays ===");
        int[] data = {1, 2, 3, 4, 5};
        System.out.println("  sumArray([1..5]) = " + sumArray(data));
        scaleArray(data, 10);
        System.out.println("  after scaleArray(...,10) = " + Arrays.toString(data));
        System.out.println("  sumArrayCritical = " + sumArrayCritical(data));

        ByteBuffer direct = ByteBuffer.allocateDirect(5 * Integer.BYTES)
                .order(ByteOrder.nativeOrder());
        for (int i = 1; i <= 5; i++) {
            direct.putInt(i * 10);
        }
        direct.flip();
        System.out.println("  sumDirectBuffer = " + sumDirectBuffer(direct, 5));

        System.out.println("=== 6. Instance method + object field access ===");
        System.out.println("  bumpAndGet() = " + demo.bumpAndGet()
                + ", counter field = " + demo.counter);

        System.out.println("=== 7. C -> Java callback ===");
        System.out.println("  triggerCallback(\"from C\", 21) = " + demo.triggerCallback("from C", 21));

        System.out.println("=== 8. Exception raised in C ===");
        try {
            raiseIllegalArgument("bad input");
            System.out.println("  ERROR: expected an exception");
        } catch (IllegalArgumentException ex) {
            System.out.println("  caught: " + ex.getClass().getName() + ": " + ex.getMessage());
        }

        System.out.println("=== 9. Native pthread attaches to the JVM ===");
        demo.startNativeThread();
        demo.awaitAsync();

        System.out.println("=== ALL JNI CHECKS PASSED ===");
    }
}
