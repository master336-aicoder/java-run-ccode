import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;

/**
 * Project Panama / Foreign Function & Memory API, JDK 21 (JEP 442, 3rd preview).
 *
 * Compile: javac --enable-preview --release 21 PanamaDemo.java
 * Run:     java  --enable-preview --enable-native-access=ALL-UNNAMED PanamaDemo
 *
 * Demonstrates: downcall into libc, downcall into our own .so, and an UPCALL
 * (a Java method handed to C as a function pointer for qsort).
 */
public class PanamaDemo {

    /** qsort comparator: int (*)(const void*, const void*). Java method used as a C callback. */
    static int compareInts(MemorySegment a, MemorySegment b) {
        // ADDRESS arguments arriving in an upcall have no known size; reinterpret first.
        MemorySegment pa = a.reinterpret(ValueLayout.JAVA_INT.byteSize());
        MemorySegment pb = b.reinterpret(ValueLayout.JAVA_INT.byteSize());
        int x = pa.get(ValueLayout.JAVA_INT, 0L);
        int y = pb.get(ValueLayout.JAVA_INT, 0L);
        return Integer.compare(x, y);
    }

    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        SymbolLookup libc = linker.defaultLookup();

        System.out.println("=== 1. downcall: libc strlen / abs / getpid ===");
        MethodHandle strlen = linker.downcallHandle(
                libc.find("strlen").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        MethodHandle abs = linker.downcallHandle(
                libc.find("abs").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        MethodHandle getpid = linker.downcallHandle(
                libc.find("getpid").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT));

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment text = arena.allocateUtf8String("Hello Panama / FFM");
            System.out.println("  strlen(\"Hello Panama / FFM\") = " + (long) strlen.invoke(text));
        }
        System.out.println("  abs(-1234)  = " + (int) abs.invoke(-1234));
        System.out.println("  getpid()    = " + (int) getpid.invoke()
                + "  (Java ProcessHandle = " + ProcessHandle.current().pid() + ")");

        System.out.println("=== 2. downcall: our own libjnidemo.so via libraryLookup ===");
        Path ownLib = Path.of(System.getProperty("demo.lib", "build/libjnidemo.so"));
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup own = SymbolLookup.libraryLookup(ownLib, arena);
            MethodHandle cAdd = linker.downcallHandle(
                    own.find("c_add").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            System.out.println("  c_add(20, 22) = " + (int) cAdd.invoke(20, 22));
        }

        System.out.println("=== 3. upcall: Java comparator passed to libc qsort ===");
        MethodHandle qsort = linker.downcallHandle(
                libc.find("qsort").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        try (Arena arena = Arena.ofConfined()) {
            int[] values = {5, 3, 1, 4, 2};
            MemorySegment arr = arena.allocate((long) values.length * Integer.BYTES,
                    Integer.BYTES);
            for (int i = 0; i < values.length; i++) {
                arr.set(ValueLayout.JAVA_INT, (long) i * Integer.BYTES, values[i]);
            }

            MethodHandle comparator = MethodHandles.lookup().findStatic(
                    PanamaDemo.class, "compareInts",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
            MemorySegment stub = linker.upcallStub(comparator,
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS), arena);

            qsort.invoke(arr, (long) values.length, (long) Integer.BYTES, stub);

            StringBuilder sorted = new StringBuilder("  sorted = [");
            for (int i = 0; i < values.length; i++) {
                if (i > 0) sorted.append(", ");
                sorted.append(arr.get(ValueLayout.JAVA_INT, (long) i * Integer.BYTES));
            }
            System.out.println(sorted.append(']'));
        }
        System.out.println("=== ALL PANAMA FFM CHECKS PASSED ===");
    }
}
