package bench;

import com.example.jni.NativeDemo;

/** Rough order-of-magnitude comparison: inlined Java call vs JNI transition. */
public class JniBench {

    private static volatile int sink = 1;

    static int javaAdd(int a, int b) {
        return a + b;
    }

    public static void main(String[] args) {
        final int n = 10_000_000;
        long sum = 0;

        // Warm up JIT and the JNI resolution path.
        for (int i = 0; i < 500_000; i++) {
            sum += javaAdd(i, sink);
            sum += NativeDemo.add(i, sink);
        }

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            sum += javaAdd(i, sink);
        }
        long t1 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            sum += NativeDemo.add(i, sink);
        }
        long t2 = System.nanoTime();

        System.out.printf("  sink=%d  (n=%d)%n", sum, n);
        System.out.printf("  Java static call : %8.2f ns/op%n", (t1 - t0) * 1.0 / n);
        System.out.printf("  JNI call         : %8.2f ns/op%n", (t2 - t1) * 1.0 / n);
        System.out.printf("  ratio            : %8.2f x%n",
                (t2 - t1) * 1.0 / (t1 - t0));
    }
}
