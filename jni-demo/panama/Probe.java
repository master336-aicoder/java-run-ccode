import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/** API probe: verify the exact JDK 21 (JEP 442, 3rd preview) FFM signatures. */
public class Probe {
    public static void main(String[] args) throws Throwable {
        Linker linker = Linker.nativeLinker();
        SymbolLookup lookup = linker.defaultLookup();
        System.out.println("find(strlen) = " + lookup.find("strlen").isPresent());
        System.out.println("find(abs)    = " + lookup.find("abs").isPresent());

        MethodHandle strlen = linker.downcallHandle(
                lookup.find("strlen").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment s = arena.allocateUtf8String("Hello Panama");
            System.out.println("strlen(\"Hello Panama\") = " + (long) strlen.invoke(s));
        }

        MethodHandle abs = linker.downcallHandle(
                lookup.find("abs").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        System.out.println("abs(-7) = " + (int) abs.invoke(-7));

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment arr = arena.allocate(5L * 4L, 4L);
            arr.set(ValueLayout.JAVA_INT, 0L, 42);
            System.out.println("segment[0] = " + arr.get(ValueLayout.JAVA_INT, 0L));
        }
    }
}
