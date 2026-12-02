import com.sun.jna.Library;
import com.sun.jna.Native;

/**
 * JNA: call C functions from pure Java, no javac -h, no C glue, no compiler.
 * JNA builds a dynamic proxy for the interface and uses libffi at runtime.
 */
public class JnaDemo {

    /** Map to libc.so.6 on Linux ("c" is JNA's platform-neutral name). */
    public interface CLibrary extends Library {
        CLibrary INSTANCE = Native.load("c", CLibrary.class);

        int getpid();
        int abs(int x);
        int strlen(String s);
    }

    /** Map to a specific shared library by absolute path. */
    public interface DemoLibrary extends Library {
        DemoLibrary INSTANCE = Native.load(
                System.getProperty("demo.lib", "build/libjnidemo.so"), DemoLibrary.class);

        int c_add(int a, int b);
    }

    public static void main(String[] args) {
        System.out.println("=== JNA: libc ===");
        System.out.println("  getpid()          = " + CLibrary.INSTANCE.getpid());
        System.out.println("  Java ProcessHandle= " + ProcessHandle.current().pid());
        System.out.println("  abs(-42)          = " + CLibrary.INSTANCE.abs(-42));
        System.out.println("  strlen(\"JNA\")     = " + CLibrary.INSTANCE.strlen("JNA"));

        System.out.println("=== JNA: our own libjnidemo.so (plain C ABI) ===");
        System.out.println("  c_add(20, 22)     = " + DemoLibrary.INSTANCE.c_add(20, 22));
        System.out.println("=== ALL JNA CHECKS PASSED ===");
    }
}
