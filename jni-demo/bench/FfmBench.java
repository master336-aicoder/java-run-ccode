package bench;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/** Rough order-of-magnitude comparison: Java call vs FFM downcall (JDK 21 preview). */
public class FfmBench {

    private static volatile int sink = -7;

    static int javaAbs(int x) {
        return Math.abs(x);
    }

    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        MethodHandle abs = linker.downcallHandle(
                linker.defaultLookup().find("abs").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        final int n = 10_000_000;
        long sum = 0;

        for (int i = 0; i < 500_000; i++) {
            sum += javaAbs(sink);
            sum += (int) abs.invoke(sink);
        }

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            sum += javaAbs(sink);
        }
        long t1 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            sum += (int) abs.invoke(sink);
        }
        long t2 = System.nanoTime();

        System.out.printf("  sink=%d  (n=%d)%n", sum, n);
        System.out.printf("  Java Math.abs   : %8.2f ns/op%n", (t1 - t0) * 1.0 / n);
        System.out.printf("  FFM downcall    : %8.2f ns/op%n", (t2 - t1) * 1.0 / n);
        System.out.printf("  ratio           : %8.2f x%n",
                (t2 - t1) * 1.0 / (t1 - t0));
    }
}
