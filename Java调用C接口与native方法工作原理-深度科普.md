# Java 是如何调用 C 语言接口的？native 方法的完整工作原理

> 这不是一篇「JNI 入门 Hello World」。本文从 **class 文件里的 `ACC_NATIVE` 标志**讲起，一路拆到 **HotSpot 的线程状态切换、`JNIEnv*` 函数表、局部/全局引用句柄、Modified UTF-8、pending exception 模型**，再对比 **JNA 与 Project Panama FFM**，最后给出四条路径的**实测调用开销**。
>
> 文中所有代码、命令与输出都在 **麒麟 V10 SP3 验证服务器 `192.168.1.11`**（OpenJDK 21.0.2 + GCC 7.3.0 + glibc 2.28）上真实编译运行通过；完整示例工程见 `jni-demo/`，原始输出见 `docs/verification/jni-*.txt`，全部编译与运行命令集中整理在 **第 14 节**。
>
> 代码仓库：`https://pa.master336.cn:3080/share/java-run-ccode.git` —— `git clone` 后进入 `jni-demo/` 执行 `bash build.sh` 即可复现。

---

## 0. 先给结论：Java 调 C 的四条路

| 路径 | 要不要写 C 代码 | 机制 | JDK 21 状态 | 典型场景 |
| --- | --- | --- | --- | --- |
| **JNI** | **要**（生成头文件 + 实现 `.c` + 编译 `.so`） | JVM 内置原生调用协议，`JNIEnv*` 函数表 | 稳定，JDK 1.1 起 | 高性能、深度集成、需要 C 回调 Java、操作 Java 对象 |
| **JNA** | 不要 | Java 动态代理 + `libffi` 运行时构造调用栈 | 第三方库（本文用 5.15.0） | 快速调系统 API、运维脚本、原型验证 |
| **JNR** | 不要 | 编译期/运行期生成桩，基于 `libffi` | 第三方库 | 比 JNA 更轻，生态小于 JNA |
| **Panama FFM** | 不要（可直接调已有 `.so`） | `Linker` + `MethodHandle` + `MemorySegment` + `Arena` | JDK 21 为 **第三预览**（JEP 442），JDK 22 起正式（JEP 454） | 新项目首选：类型安全、可 upcall、内存受控 |

一句话：**JNI 是 JVM 的「原生扩展协议」，JNA/JNR 是「用 Java 模拟 C 调用」，FFM 是「JVM 官方重做的、不依赖 C 胶水的新一代外部函数接口」**。它们最终都落在同一件事上：按目标平台的 ABI，把参数放进正确的寄存器/栈位置，然后跳到一个机器码地址。

---

## 1. 为什么 Java 必须能调 C

JVM 提供托管堆、GC、字节码验证、跨平台，但也划出了一道边界：

- **操作系统与硬件**：文件锁、`epoll`、`io_uring`、GPU(CUDA)、密码学加速、串口、驱动，只有 C API。
- **既有生态**：OpenSSL、ffmpeg、OpenCV、SQLite、TensorFlow C API、数据库客户端库，重写成本不可接受。
- **性能与数据布局**：SIMD、零拷贝、紧凑结构体、大块连续内存、直接内存访问。
- **语言互操作**：与 C/C++/Rust 组件集成。

而 Java 的方法调用默认是「**在 JVM 内部、按字节码语义、由解释器/JIT 执行**」。要跨出 JVM，必须解决四个问题：

1. **代码在哪**：目标函数在某个 `.so`/`.dll` 里，要找到并加载它；
2. **怎么调用**：Java 的调用约定与 C 的 ABI 不同，需要一层「适配器」搬运参数；
3. **数据怎么表示**：`String`、`int[]`、对象引用在 C 眼里是什么；
4. **谁管生命周期**：GC 会移动对象，C 持有的指针怎么办；异常怎么跨语言传递；线程怎么回来。

JNI 就是 JVM 官方给出的答案。

---

## 2. 前置知识：ABI、符号与动态链接

### 2.1 ABI 到底是什么

ABI（Application Binary Interface）是机器码层面的「协议」，比 API 更底层，至少约定：

- **调用约定**：x86-64 System V 下，前 6 个整数/指针参数走 `rdi, rsi, rdx, rcx, r8, r9`，返回值在 `rax`；栈 16 字节对齐；哪些寄存器由调用方保存。
- **类型大小与对齐**：`int`=4、`long`=8（LP64）、指针=8、结构体填充规则。
- **符号命名**：C 基本不修饰名字；C++ 会做 name mangling（所以给 Java 用的 C++ 导出函数必须包 `extern "C"`）。
- **二进制格式**：Linux 是 ELF，动态库要编译成 **PIC**（`-fPIC`），通过 GOT/PLT 做符号重定位。

实测（麒麟服务器）：

```
$ readelf -d build/libjnidemo.so | grep -E "NEEDED|SONAME"
 0x0000000000000001 (NEEDED)   共享库：[libpthread.so.0]
 0x0000000000000001 (NEEDED)   共享库：[libc.so.6]
```

我们的 `.so` 只依赖 `libc` 与 `libpthread`——**它不链接 JVM**，因为 JNI 函数表是运行时由 JVM 通过 `JNIEnv*` 传进来的，不需要编译期链接 `libjvm.so`。这一点常被误解。

### 2.2 `dlopen` / `dlsym` 与 `java.library.path`

C 侧加载动态库是 `dlopen("libfoo.so", RTLD_LAZY)` + `dlsym(handle, "func")`。Java 侧的 `System.loadLibrary` 最终也走这条路：

```
System.loadLibrary("jnidemo")
  -> Runtime.loadLibrary0(...)
  -> ClassLoader.loadLibrary(...)
  -> JVM_LoadLibrary -> os::dll_load -> dlopen
```

但「去哪里找文件」由 **`java.library.path`** 决定。实测默认值为：

```
java.library.path = /usr/java/packages/lib
    /usr/lib64
    /lib64
    /lib
    /usr/lib
```

**负向验证**（故意不指定路径）：

```
$ java -cp build/classes com.example.jni.NativeDemo
Exception in thread "main" java.lang.UnsatisfiedLinkError: no jnidemo in java.library.path:
 /usr/java/packages/lib:/usr/lib64:/lib64:/lib:/usr/lib
  at java.base/java.lang.ClassLoader.loadLibrary(ClassLoader.java:2458)
  at java.base/java.lang.Runtime.loadLibrary0(Runtime.java:916)
  at java.base/java.lang.System.loadLibrary(System.java:2063)
  at com.example.jni.NativeDemo.<clinit>(NativeDemo.java:19)
```

而 `LD_LIBRARY_PATH` 会被 HotSpot 并入默认的 `java.library.path`（实测有效）：

```
$ LD_LIBRARY_PATH=/opt/jni-demo/build java -cp build/classes com.example.jni.NativeDemo
=== 1. JNIEnv / ABI introspection ===
  GetVersion=0x00150000, ...
```

工程上推荐**显式** `-Djava.library.path=...` 或 `System.load(绝对路径)`，不要依赖 `LD_LIBRARY_PATH` 的隐式行为。还有一个容易踩的坑：**同一个 `.so` 不能被两个不同的 ClassLoader 同时 `loadLibrary`**，否则抛 `UnsatisfiedLinkError: Native Library ... already loaded in another classloader`（Web 容器热部署的经典故障）；库只在加载它的 ClassLoader 被 GC 卸载时才调用 `JNI_OnUnload`。

---

## 3. native 方法在 class 文件里长什么样

### 3.1 `ACC_NATIVE`，而且**没有字节码**

Java 源码：

```java
public class NativeDemo {
    static { System.loadLibrary("jnidemo"); }
    public static native int add(int a, int b);
    public native int triggerCallback(String message, int value);
}
```

`javac` 之后，用 `javap -p -v` 看 class 文件（服务器实测输出）：

```
  public static native int add(int, int);
    descriptor: (II)I
    flags: (0x0109) ACC_PUBLIC, ACC_STATIC, ACC_NATIVE

  public int onNativeEvent(java.lang.String, int);   // 对照：普通 Java 方法
    descriptor: (Ljava/lang/String;I)I
    flags: (0x0001) ACC_PUBLIC
    Code:
      stack=3, locals=3, args_size=3
```

关键差异：

- `0x0100` 是 `ACC_NATIVE`（`0x0109` = `ACC_PUBLIC|ACC_STATIC|ACC_NATIVE`）；本文示例共 **13 个 `ACC_NATIVE`**。
- native 方法**没有 `Code` 属性**——它没有字节码可解释/编译。JVM 看到这个标志，就知道「实现不在 class 里，去 native 函数表里找」。
- `descriptor`（`(II)I`、`([I)J`、`(Ljava/lang/String;I)I`）是**方法签名**，也是 `javac -h` 生成 C 函数原型、以及 `GetMethodID` 传参的唯一依据。写错一个分号就是 `NoSuchMethodError`。

> `descriptor` 里的 `I/J/[I/Ljava/lang/String;` 就是 JVM 类型描述符，JNI 的 `GetMethodID(env, cls, "onNativeEvent", "(Ljava/lang/String;I)I")` 必须一字不差。

### 3.2 `javac -h` 生成的头文件（真实产物）

```bash
javac -encoding UTF-8 -h build/include -d build/classes \
      jni/src/main/java/com/example/jni/NativeDemo.java
```

生成 `com_example_jni_NativeDemo.h`（已归档到 `jni-demo/generated/`）：

```c
/* DO NOT EDIT THIS FILE - it is machine generated */
#include <jni.h>
/* Header for class com_example_jni_NativeDemo */
#ifndef _Included_com_example_jni_NativeDemo
#define _Included_com_example_jni_NativeDemo
#ifdef __cplusplus
extern "C" {
#endif
/*
 * Class:     com_example_jni_NativeDemo
 * Method:    add
 * Signature: (II)I
 */
JNIEXPORT jint JNICALL Java_com_example_jni_NativeDemo_add
  (JNIEnv *, jclass, jint, jint);

/*
 * Class:     com_example_jni_NativeDemo
 * Method:    triggerCallback
 * Signature: (Ljava/lang/String;I)I
 */
JNIEXPORT jint JNICALL Java_com_example_jni_NativeDemo_triggerCallback
  (JNIEnv *, jobject, jstring, jint);
/* ... 共 13 个声明 ... */
#ifdef __cplusplus
}
#endif
#endif
```

命名规则与三个细节：

1. **符号名** = `Java_` + 包名（`.`→`_`）+ 类名 + `_` + 方法名。本文 `com.example.jni.NativeDemo.add` → `Java_com_example_jni_NativeDemo_add`。
2. **重载方法**要用「长名」：在方法名后再加 `__` + 参数描述符（如 `Java_..._foo__I`），否则短名冲突。
3. **第二个参数**：`static native` 收到 `jclass`（类对象），实例 `native` 收到 `jobject`（`this`）。头文件里 `add` 是 `jclass`，`triggerCallback` 是 `jobject`，实测一致。
4. `extern "C"` 是为了让 C++ 编译时不 mangling；`JNIEXPORT` 在 Linux 上展开为 `__attribute__((visibility("default")))`，`JNICALL` 在 x86-64 Linux 上为空（调用约定已由 ABI 统一）。

**工程建议**：C 实现文件里 `#include` 这个生成的头文件。这样 GCC 会逐字比对函数签名，Java 侧改了参数而 C 侧没跟上时**编译期就报错**，而不是运行期 `UnsatisfiedLinkError`。本文的 `jnidemo.c` 就是这么做的。

---

## 4. 一次 native 调用的完整生命周期

这是全文核心。

```mermaid
sequenceDiagram
    participant J as Java 调用点
    participant V as JVM (HotSpot)
    participant L as NativeLookup / 函数表
    participant C as C 函数 (.so)

    J->>V: invokevirtual/invokestatic 命中 ACC_NATIVE
    V->>V: 首次调用: prepare_native_call<br/>生成 signature handler
    V->>L: 解析符号 (按名 或 RegisterNatives)
    L->>L: 缓存到 method->native_function
    V->>V: 参数按 ABI 搬运; 追加 JNIEnv*, jclass/jobject
    V->>V: 线程状态 _thread_in_Java → _thread_in_native
    V->>C: 跳转到机器码地址
    C->>C: (*env)->Xxx(...) 通过函数表回调 JVM
    C-->>V: return (可能带 pending exception)
    V->>V: _thread_in_native → _thread_in_vm/Java<br/>检查 safepoint 与 pending exception
    V-->>J: 返回结果 或 抛异常
```

### 4.1 阶段一：加载与符号解析

`System.loadLibrary` 在类的 `<clinit>` 里执行，把 `.so` `dlopen` 进进程。JVM 会先调用库里可选的 `JNI_OnLoad(JavaVM*, void*)`（见第 7 节）。

首次调用某个 native 方法时，HotSpot 通过 `NativeLookup` 解析函数地址：

- **按名解析**：`dlsym(handle, "Java_com_example_jni_NativeDemo_add")`。本文 `nm -D` 实测导出了 12 个 `Java_com_example_jni_NativeDemo_*` 符号。
- **动态注册**：如果 `JNI_OnLoad` 里调用了 `RegisterNatives`，JVM 直接查注册表，**不需要符号**。

实测证据（`nm -D build/libjnidemo.so`）：

```
0000000000001280 T Java_com_example_jni_NativeDemo_add
0000000000001290 T Java_com_example_jni_NativeDemo_reverse
... 共 12 个 Java_com_... 符号 ...
0000000000001970 T JNI_OnLoad
0000000000001a70 T JNI_OnUnload
0000000000001ae0 T c_add
```

**注意：`registeredMultiply` 没有对应的 `Java_...` 符号**，但 Java 侧 `registeredMultiply(6, 7)` 照样返回 `42`——因为它由 `RegisterNatives` 注册。这是「按名」与「动态注册」两条解析路径最直观的证明。

解析到的地址缓存在 `Method::_native_function` 中，后续调用直接跳转，不再 `dlsym`。

### 4.2 阶段二：参数搬运（signature handler）

Java 的调用约定（解释器栈帧 / JIT 寄存器分配）与 C 的 System V ABI 不同。JVM 为首次调用生成一个 **signature handler**：把 Java 调用点的参数按描述符翻译成 C 侧期望的位置，并在最前面补两个「隐藏参数」：

```
C 函数签名 = (JNIEnv *env, jclass/jobject self_or_clazz, <Java 声明的参数...>)
```

例如 `add(int a, int b)` 在 C 里是 `(JNIEnv*, jclass, jint, jint)`；`triggerCallback(String, int)` 是 `(JNIEnv*, jobject, jstring, jint)`。此外，若 native 方法声明为 `synchronized`，monitor 的加锁/解锁由 JVM 的 native wrapper 负责，C 代码不用管。

### 4.3 阶段三：线程状态切换（最容易被忽略的一层）

HotSpot 的 `JavaThread` 有状态机：`_thread_in_Java` → `_thread_in_vm` → `_thread_in_native` → 返回。

- 进入 native 前，JVM 把线程标记为 `_thread_in_native`，表示「这个线程正在跑外部代码」。
- **处于 native 状态的线程不阻塞 Safepoint**：GC 需要 STW 时，正在执行 C 代码的线程不必停下（它不碰 Java 堆的活对象状态，除非通过 JNI 函数）。这也是为什么 native 方法里长时间阻塞**不会**直接卡死 GC，但会让该线程迟迟不回来。
- 从 native 返回时，JVM 走 `check_special_condition_for_native_trans`：检查是否有 pending safepoint、是否有挂起的异常、是否需要切回 `_thread_in_Java`。

这层状态切换，加上参数搬运、句柄解析、以及「native 调用是 JIT 的优化屏障（不能被内联、不能跨过它做逃逸分析）」，共同构成了第 9 节实测的十几纳秒开销。

### 4.4 阶段四：`JNIEnv*` 到底是什么

很多文章把 `JNIEnv` 说成「一个上下文对象」，其实在 C 里它**就是一张函数表的二级指针**。`jni.h` 里（C 编译视角）大致是：

```c
struct JNINativeInterface_ {
    jint (*GetVersion)(JNIEnv *env);
    jclass (*FindClass)(JNIEnv *env, const char *name);
    jmethodID (*GetMethodID)(JNIEnv *env, jclass clazz, const char *name, const char *sig);
    jobject (*NewGlobalRef)(JNIEnv *env, jobject obj);
    /* ... 230+ 个函数指针 ... */
};

#ifdef __cplusplus
typedef _JNIEnv JNIEnv;      // C++: 一个类，成员函数转发到 functions
#else
typedef const struct JNINativeInterface_ *JNIEnv;   // C: 指向函数表的指针
#endif
```

所以 C 代码里必须写：

```c
(*env)->GetVersion(env);          // C: 先解引用函数表，再传 env 自身
env->GetVersion();                // C++: 语法糖，等价
```

`JNIEnv*` 是**线程局部**的：每个 Java 线程有自己的 JNIEnv，绝不能跨线程传递或缓存。进程级、可跨线程共享的是 `JavaVM*`（本文 `g_vm`），它只有 `GetEnv` / `AttachCurrentThread` 等少数方法。

实测 `libraryInfo()` 输出（服务器）：

```
GetVersion=0x00150000, sizeof(void*)=8, sizeof(jint)=4,
sizeof(jlong)=8, sizeof(jobject)=8, sizeof(JNIEnv*)=8
```

`0x00150000` 是 **`JNI_VERSION_21`**（`0x15` = 21），不是「1.21」。JDK 9 之后 JNI 版本号跟 JDK 主版本走（`JNI_VERSION_9 = 0x00090000` … `JNI_VERSION_21 = 0x00150000`）。库在 `JNI_OnLoad` 里返回自己要求的**最低版本**（本文返回 `JNI_VERSION_1_8`），JVM 报告的是它支持的最高版本。

### 4.5 阶段五：对象、引用与 GC

这是 JNI 最精妙也最危险的部分。**`jobject` 不是 C 指针**，而是一个 **opaque handle**（HotSpot 里是 `JNIHandleBlock` 中槽位的间接句柄）。原因是 GC 会移动对象（复制/整理），如果 C 直接持有对象地址，GC 后地址就失效了。句柄表是稳定的中间层：

```
jobject (句柄) -> JNIHandleBlock 槽位 -> oop (真实对象地址, GC 后 JVM 更新)
```

因此 JNI 代码**永远不能**把 `jobject` 强转成结构体指针去读字段，必须走 `GetFieldID` / `GetIntField` 等函数。本文 `bumpAndGet()` 实测：

```
=== 6. Instance method + object field access ===
  bumpAndGet() = 11, counter field = 11
```

C 侧实现：

```c
JNIEXPORT jint JNICALL
Java_com_example_jni_NativeDemo_bumpAndGet(JNIEnv *env, jobject self) {
    jclass cls = (*env)->GetObjectClass(env, self);
    jfieldID fid = (*env)->GetFieldID(env, cls, "counter", "I");  // "I" = int 描述符
    jint v = (*env)->GetIntField(env, self, fid);
    v += 1;
    (*env)->SetIntField(env, self, fid, v);                        // 真的改了 Java 对象字段
    (*env)->DeleteLocalRef(env, cls);
    return v;
}
```

顺带两个重要事实：

- **JNI 忽略 Java 访问控制**：`GetFieldID`/`GetMethodID` 能拿到 `private` 字段和方法。本文 `onAsyncDone` 是 `private`，C 侧照样缓存并调用成功。这是 JNI 的能力，也是它的风险。
- **`jfieldID` / `jmethodID` 不需要全局引用**，但**它们所属的类必须保持存活**，否则类被卸载后 ID 失效。这就是第 7 节要缓存全局 `jclass` 的原因。

**三类引用**：

| 类型 | 创建 | 生命周期 | 用途 |
| --- | --- | --- | --- |
| 局部引用 | 大多数 JNI 函数返回、传入的参数 | native 方法返回时自动释放（帧级局部引用表） | 单次调用内使用 |
| 全局引用 | `NewGlobalRef` | 显式 `DeleteGlobalRef` | 跨调用、跨线程缓存 |
| 弱全局引用 | `NewWeakGlobalRef` | 不阻止 GC | 缓存类但不阻止卸载 |

局部引用表容量有限：在 native 里循环创建大量局部引用而不 `DeleteLocalRef`，会 **"local reference table overflow"** 崩溃。本文在 `bumpAndGet` / `triggerCallback` / `raiseIllegalArgument` 里都显式 `DeleteLocalRef`。

### 4.6 阶段六：返回、异常与线程回归

C 函数 `return` 后，JVM：

1. 把线程状态从 `_thread_in_native` 切回；
2. 检查 **pending exception**（见第 5 节）；
3. 把 `jint`/`jobject` 等转换回 Java 值，交给调用点。

---

## 5. 数据转换：字符串、数组、直接内存

### 5.1 基本类型映射（实测值）

| Java | JNI C 类型 | 大小(x86-64 Linux) |
| --- | --- | --- |
| `boolean` | `jboolean` (`unsigned char`) | 1 |
| `char` | `jchar` (`unsigned short`) | 2 |
| `int` | `jint` | 4 |
| `long` | `jlong` | 8 |
| `float`/`double` | `jfloat`/`jdouble` | 4 / 8 |
| 任意对象 | `jobject`（句柄，不是地址） | 8 |

注意 `boolean` 是 1 字节、`char` 是 2 字节 **UTF-16 code unit**，与 C 的 `char` 完全不同。

### 5.2 字符串：UTF-16 vs Modified UTF-8（实测印证）

Java `String` 内部是 UTF-16。JNI 提供两组 API：

- `GetStringChars` / `NewString`：拿到 `jchar*`（UTF-16），适合正确处理 BMP 字符；
- `GetStringUTFChars` / `NewStringUTF`：**Modified UTF-8**，不是标准 UTF-8。

Modified UTF-8 与标准 UTF-8 有两点关键差异：

1. `U+0000` 编码为 `0xC0 0x80`（避免 C 字符串里的 `\0` 截断）；
2. **补充字符（U+10000 以上，如 emoji）按 UTF-16 代理对分别编码**，每个代理 3 字节，共 **6 字节**（标准 UTF-8 是 4 字节）。

本文实测恰好印证：

```
stringInfo("中文A😀") = GetStringLength=5 (UTF-16 units),
                        GetStringUTFLength=13 (modified UTF-8 bytes), sizeof(jchar)=2
```

拆解：`中文` = 2 个 UTF-16 unit、Modified UTF-8 各 3 字节 = 6；`A` = 1 unit / 1 字节；`😀` = **2 个代理 unit** / **6 字节**。合计 `5` units、`13` 字节。如果误以为它是标准 UTF-8，就会算出 11 字节，直接导致缓冲区算错。

> 这也是为什么**不要把 `NewStringUTF` 用在含补充字符的 C 字符串上**，以及为什么跨边界传递文本时优先用 `GetStringChars`/`NewString`（UTF-16）或显式 `GetStringRegion` 指定编码。本文 `reverse()` 用 UTF-16 实现，实测 `reverse("Hello-JNI-中文") = 文中-INJ-olleH`。

`GetStringUTFChars` 返回的指针**可能是拷贝**，必须配对 `ReleaseStringUTFChars`；忘记释放会泄漏。`GetStringCritical` 可能直接给你堆内地址，但期间**不能调用其他 JNI 函数、不能阻塞**，否则可能死锁或触发 GC 相关问题。

### 5.3 数组：pin 还是 copy

`GetIntArrayElements` 的语义是「**pin 或 copy，由 JVM 决定**」——不要假设拿到的是 Java 数组的地址。

```c
jint *elems = (*env)->GetIntArrayElements(env, arr, NULL);
for (jsize i = 0; i < n; ++i) sum += elems[i];
(*env)->ReleaseIntArrayElements(env, arr, elems, JNI_ABORT);  // 只读：不回写
```

`Release` 的第三个模式参数：

- `0`：把 C 侧修改**提交回** Java 数组（本文 `scaleArray` 用它把 `[1..5]` 变成 `[10,20,30,40,50]`）；
- `JNI_ABORT`：**丢弃**修改，不回写（本文 `sumArray` 只读，用这个避免一次无谓拷贝）。

实测：

```
sumArray([1..5]) = 15
after scaleArray(...,10) = [10, 20, 30, 40, 50]
sumArrayCritical = 150
sumDirectBuffer = 150
```

`GetPrimitiveArrayCritical` / `ReleasePrimitiveArrayCritical` 是更强的「临界区」：JVM 尽量给你直接指针（避免拷贝），但**临界区内禁止调用绝大多数 JNI 函数、禁止阻塞、禁止长循环**，因为可能暂停 GC。适合「一次大块 memcpy 立刻退出」。

**零拷贝的正规做法**是 `ByteBuffer.allocateDirect()` + `GetDirectBufferAddress`：

```c
int *p = (int *)(*env)->GetDirectBufferAddress(env, buf);   // 直接内存地址，无拷贝
```

本文 `sumDirectBuffer` 实测 `150`。注意 Java 侧要 `order(ByteOrder.nativeOrder())` 保证字节序与 C 一致。

### 5.4 性能上的直接结论

**一次调用搬一大块，远优于多次调用各搬一点。** 每次 JNI 调用都有固定开销（第 9 节实测 ~11.5 ns），而且 `Get*ArrayElements` 可能触发拷贝。批量数据用 DirectBuffer / 一次传数组 / 临界区短进短出。

---

## 6. 异常、回调与线程

### 6.1 pending exception：C 里没有 try/catch

JNI 的异常是「**挂起（pending）**」模型，不是抛-捕模型：

```c
jclass ex = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
(*env)->ThrowNew(env, ex, "C 层主动抛出: bad input");   // 只设置 pending exception
return;                                                 // 必须尽快返回，让 JVM 去抛
```

规则：

- `ThrowNew` / `Throw` 之后，native 方法应**立即返回**；
- 有 pending exception 时，**只能调用少数安全 JNI 函数**（`ExceptionCheck`、`ExceptionClear`、`ExceptionDescribe`、`DeleteLocalRef`、`Release*`、`ExceptionOccurred` 等），调用其它函数（如 `CallIntMethod`、`NewStringUTF`）行为未定义；
- 回到 Java 后，异常在调用点正常抛出。

实测：

```
=== 8. Exception raised in C ===
  caught: java.lang.IllegalArgumentException: C 层主动抛出: bad input
```

C 回调 Java 方法后也必须检查异常：

```c
jint r = (*env)->CallIntMethod(env, self, mid, message, value);
jboolean pending = (*env)->ExceptionCheck(env);
(*env)->DeleteLocalRef(env, cls);   // DeleteLocalRef 在 pending 时仍允许
if (pending) return -1;             // 不要吞掉 Java 异常
```

实测 `triggerCallback("from C", 21) = 43`：C 调 Java 的 `onNativeEvent` 返回 `42`，C 再加 1。

### 6.2 原生线程回调 Java：`AttachCurrentThread`

`JNIEnv*` 是线程局部的。一个用 `pthread_create` 起来的 C 线程**没有 JNIEnv**，也**没有被 JVM 认识**。要回调 Java，必须：

```c
JavaVMAttachArgs args = { JNI_VERSION_1_8, (char *)"jni-demo-native-thread", NULL };
(*g_vm)->AttachCurrentThread(g_vm, (void **)&env, &args);
/* 现在有 env 了，可以调 JNI 函数 */
(*env)->CallVoidMethod(env, target, g_asyncMethod, name);
(*g_vm)->DetachCurrentThread(g_vm);
```

**这里有一个几乎所有人都踩过的坑**：在 attached native 线程里调用 `FindClass("com/example/jni/NativeDemo")` 会失败，因为该线程没有 Java 栈帧，JVM 只能用 **bootstrap class loader**，而应用类在 AppClassLoader 下。

正确做法是在 `JNI_OnLoad` 里（此时有加载库的类加载器上下文）把类缓存成**全局引用**，并缓存 `jmethodID`：

```c
static jclass g_clazz = NULL;
static jmethodID g_asyncMethod = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8);
    jclass local = (*env)->FindClass(env, "com/example/jni/NativeDemo");
    g_clazz = (jclass)(*env)->NewGlobalRef(env, local);   // 局部引用不能跨线程
    (*env)->DeleteLocalRef(env, local);
    g_asyncMethod = (*env)->GetMethodID(env, g_clazz,
                       "onAsyncDone", "(Ljava/lang/String;)V");
    ...
}
```

同时，传给另一个线程的 `jobject` 必须是 `NewGlobalRef` 得到的**全局引用**（局部引用随 native 方法返回即失效）。本文 `startNativeThread()` 正是这样实现的，实测：

```
=== 9. Native pthread attaches to the JVM ===
  [Java <- pthread] onAsyncDone from jni-demo-native-thread
=== ALL JNI CHECKS PASSED ===
```

补充：`AttachCurrentThreadAsDaemon` 可让附着线程不阻止 JVM 退出；长期存活的原生线程应显式 `DetachCurrentThread`，否则 JVM 关闭时会等待/告警。

### 6.3 `-Xcheck:jni`：官方合规检查

HotSpot 提供 `-Xcheck:jni`，会校验局部引用使用、pending exception 期间的非法调用、错误的参数等，把「运行很久才崩」的问题提前暴露。本文实测：

```
$ java -Xcheck:jni -Djava.library.path=... -cp build/classes com.example.jni.NativeDemo
... ALL JNI CHECKS PASSED ...
$ grep -iE "warning|fatal|error" /tmp/checkjni.log   # 无输出
no -Xcheck:jni warnings
```

**任何上线前的 JNI 代码都应该用它跑一遍。**

---

## 7. `JNI_OnLoad` / `JNI_OnUnload` 与 `RegisterNatives`

库加载/卸载时 JVM 会调用两个可选导出函数：

```c
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved);
JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved);
```

`JNI_OnLoad` 的职责：

1. **版本协商**：`GetEnv(vm, &env, JNI_VERSION_1_8)` 成功说明 JVM 至少支持 1.8；返回你要求的版本，返回 `JNI_ERR` 会让 `loadLibrary` 失败。
2. **缓存全局引用 / methodID**（如上一节）。
3. **`RegisterNatives` 动态注册**：

```c
static jint impl_multiply(JNIEnv *env, jclass cls, jint a, jint b) {
    return a * b;                       // C 函数名任意，不必是 Java_xxx
}

static JNINativeMethod dynamicMethods[] = {
    { "registeredMultiply", "(II)I", (void *)impl_multiply }
};

(*env)->RegisterNatives(env, g_clazz, dynamicMethods, 1);
```

动态注册的好处：

- 符号名不受 `Java_pkg_Class_method` 约束，重构包名不用改 C 符号；
- 不需要导出符号（可用 `-fvisibility=hidden` 收紧 `.so` 暴露面）；
- 避免符号冲突；少一次 `dlsym`；
- 可在运行时按条件注册不同实现（如不同 CPU 指令集）。

代价是必须在 `JNI_OnLoad` 里拿到正确的 `jclass`，且新增方法要同步维护注册表。

`JNI_OnUnload` 在**加载该库的 ClassLoader 被 GC 卸载**时调用，用来释放全局引用。注意：普通 `main` 程序退出时通常看不到它（JVM 直接结束），本文实测输出里它没出现——这是正常现象，不是 bug。

---

## 8. 另外三条路径（都在 11 服务器上实测通过）

### 8.1 JNA：不用写一行 C

```java
public interface CLibrary extends Library {
    CLibrary INSTANCE = Native.load("c", CLibrary.class);   // Linux -> libc.so.6
    int getpid();
    int abs(int x);
    int strlen(String s);
}
```

JNA 用 **Java 动态代理**拦截接口方法，把 Java 参数按 `FunctionDescriptor` 式规则转换成 C 参数，再通过 **libffi**（`ffi_prep_cif` / `ffi_call`）在运行时构造调用栈并跳转。它内部仍然加载了一个极小的 native 分发库，但**用户不需要编译任何 C 代码**。

实测：

```
=== JNA: libc ===
  getpid()           = 14443
  Java ProcessHandle = 14443        // 与 JVM 自身 PID 一致
  abs(-42)           = 42
  strlen("JNA")      = 3
=== JNA: our own libjnidemo.so (plain C ABI) ===
  c_add(20, 22)      = 42
```

注意 `c_add` 是本文故意在 `.so` 里导出的**纯 C ABI 函数**（`int c_add(int,int)`，不含 `JNIEnv`），JNA 与 FFM 都能直接调用它——**同一个 `.so` 可以被三种方式调用**。

JNA 的代价：反射 + 类型转换 + 每次调用都要做参数编组，结构体/回调需要额外类型映射，且**没有编译期检查**（方法名/签名写错要到运行期才炸）。适合胶水、工具、原型，不适合每毫秒调用几千次的热路径。

### 8.2 JNR

思路类似 JNA，但更贴近 `libffi`、倾向在运行期生成桩代码，性能通常好于 JNA，API 更接近 C。生态与文档少于 JNA，本文不做实测展开。

### 8.3 Project Panama FFM：JDK 官方的现代答案

JDK 21 里 `java.lang.foreign` 仍是**预览 API**（JEP 442，第三预览；JDK 22 的 JEP 454 转正）。编译/运行都要加 `--enable-preview --release 21`，调 native 还会有 `restricted method` 告警，用 `--enable-native-access=ALL-UNNAMED` 消除。

核心抽象：

| 抽象 | 作用 |
| --- | --- |
| `Arena` | 内存作用域，`try-with-resources` 结束时整段释放，替代手动 `free` |
| `MemorySegment` | 一段有地址、有长度、有作用域的内存视图 |
| `SymbolLookup` | 在 libc 或指定 `.so` 里查符号 |
| `FunctionDescriptor` | C 函数的参数/返回值布局 |
| `Linker.downcallHandle` | Java → C，返回可直接 `invoke` 的 `MethodHandle` |
| `Linker.upcallStub` | C → Java，把 Java 方法变成 C 函数指针 |

**downcall**（本文实测）：

```java
Linker linker = Linker.nativeLinker();
SymbolLookup libc = linker.defaultLookup();
MethodHandle strlen = linker.downcallHandle(
        libc.find("strlen").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
try (Arena arena = Arena.ofConfined()) {
    MemorySegment text = arena.allocateUtf8String("Hello Panama / FFM");
    long n = (long) strlen.invoke(text);
}
```

**加载自己的库**：

```java
SymbolLookup own = SymbolLookup.libraryLookup(
        Path.of("build/libjnidemo.so"), arena);
MethodHandle cAdd = linker.downcallHandle(own.find("c_add").orElseThrow(),
        FunctionDescriptor.of(ValueLayout.JAVA_INT,
                              ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
cAdd.invoke(20, 22);   // 42
```

**upcall**（最有价值的部分，把 Java 方法当 C 回调传给 `qsort`）：

```java
static int compareInts(MemorySegment a, MemorySegment b) {
    MemorySegment pa = a.reinterpret(ValueLayout.JAVA_INT.byteSize());
    MemorySegment pb = b.reinterpret(ValueLayout.JAVA_INT.byteSize());
    return Integer.compare(pa.get(ValueLayout.JAVA_INT, 0),
                           pb.get(ValueLayout.JAVA_INT, 0));
}

MethodHandle comparator = MethodHandles.lookup().findStatic(...);
MemorySegment stub = linker.upcallStub(comparator,
        FunctionDescriptor.of(ValueLayout.JAVA_INT,
                              ValueLayout.ADDRESS, ValueLayout.ADDRESS), arena);
qsort.invoke(arr, 5L, 4L, stub);
```

> upcall 中 `ADDRESS` 参数传进来的 `MemorySegment` **没有已知大小**，直接 `get` 会越界，必须先 `reinterpret(byteSize)`——这是 JDK 21 FFM 的一个真实细节。

实测输出：

```
=== 1. downcall: libc strlen / abs / getpid ===
  strlen("Hello Panama / FFM") = 18
  abs(-1234)  = 1234
  getpid()    = 14487  (Java ProcessHandle = 14487)
=== 2. downcall: our own libjnidemo.so via libraryLookup ===
  c_add(20, 22) = 42
=== 3. upcall: Java comparator passed to libc qsort ===
  sorted = [1, 2, 3, 4, 5]
=== ALL PANAMA FFM CHECKS PASSED ===
```

FFM 与 JNI 的本质区别：**不需要 `JNIEnv*`、不需要 jobject 句柄转换、不需要写 C 胶水层、堆外内存由 `Arena` 统一管理、原生支持 upcall**，而且 JIT 有机会把 `MethodHandle` 内联优化。代价是 JDK 21 仍是预览、JDK 版本要求高，且需要理解 `MemoryLayout`/作用域模型。

---

## 9. 实测性能：跨语言调用到底贵在哪

在 11 服务器上跑 1000 万次（预热 50 万次，用 `volatile` sink 防止 JIT 把循环优化掉）：

| 调用 | 实测 ns/op | 相对倍数 |
| --- | --- | --- |
| Java 静态小方法（可被 JIT 内联） | **0.68** | 1× |
| **JNI** `NativeDemo.add(int,int)` | **11.54** | **17.05×** |
| Java `Math.abs` | 1.06 | 1× |
| **FFM downcall** `abs` | **13.97** | **13.12×** |

> 这是数量级基准，不是 JMH：JIT 内联、CPU 频率、`volatile` 读、MethodHandle 是否常量折叠都会影响数字。但结论稳定：**一次跨语言边界调用是十几纳秒量级，比可内联的 Java 调用慢一到两个数量级**。

开销来自：

1. 线程状态切换 `_thread_in_Java → _thread_in_native → ...`；
2. signature handler 按 ABI 搬运参数、追加 `JNIEnv*` 与 `jclass/jobject`；
3. jobject 句柄解析（间接寻址）；
4. **native 调用是 JIT 的优化屏障**：不能内联，不能跨过它做逃逸分析/常量传播；
5. JNA/FFM 额外有参数编组或 MethodHandle 适配。

所以优化原则不是「把 JNI 调优到 5ns」，而是：

- **减少调用次数**：批量传数组 / DirectBuffer，而不是逐元素调用；
- **减少数据拷贝**：`GetDirectBufferAddress`、短临界区、`JNI_ABORT` 避免无谓回写；
- **把循环放进 C 侧**：一次调用处理一整块数据；
- 热路径上，FFM 因 MethodHandle 可优化，长期看比 JNI 更有潜力。

---

## 10. 崩溃、安全与工程实践清单

**最重要的一条：C 层的错误不是 Java 异常。**

| 风险 | 后果 | 对策 |
| --- | --- | --- |
| 野指针 / 越界 / `free` 后使用 | **SIGSEGV 直接终止整个 JVM**，生成 `hs_err_pid*.log`，没有任何 Java 异常可捕获 | ASan/Valgrind、`-Xcheck:jni`、core dump 分析 |
| 忘记 `ReleaseStringUTFChars` / `Release*ArrayElements` | 内存泄漏或数组被 pin 住 | 严格配对，用 RAII（C++）或 goto cleanup |
| 局部引用表溢出 | `local reference table overflow (501 entries)` | 循环内 `DeleteLocalRef`，或 `PushLocalFrame` |
| 全局引用不释放 | 对象/类加载器永不回收，元空间泄漏 | `JNI_OnUnload` 里 `DeleteGlobalRef` |
| pending exception 期间调非法 JNI 函数 | 未定义行为，通常崩溃 | 每次 `Call*Method` 后 `ExceptionCheck` |
| 跨线程传 `JNIEnv*` / 局部引用 | 随机崩溃 | `JavaVM*` + `AttachCurrentThread` + `NewGlobalRef` |
| native 线程里 `FindClass` 应用类 | 返回 NULL / `NoClassDefFoundError` | `JNI_OnLoad` 缓存全局 jclass |
| 类加载器重复加载同一 `.so` | `UnsatisfiedLinkError: already loaded in another classloader` | 库放在容器/父加载器，或 `System.load` 绝对路径 |
| ABI 不匹配 | 参数错位、栈破坏、静默数据错误 | 同架构编译、`extern "C"`、结构体 `#pragma pack`、显式宽度类型 `int32_t` |
| `NewStringUTF` 传标准 UTF-8 含 emoji | 乱码或异常 | 用 `NewString`(UTF-16) 或自行转 Modified UTF-8 |
| `-Djava.library.path` 被覆盖 | 其它 native 库找不到 | 追加而非替换，或用绝对路径 `System.load` |
| 在 critical 区调 JNI / 阻塞 | GC 停顿、死锁 | 临界区内只做纯内存操作，立即释放 |

**调试工具箱**：`-Xcheck:jni`、`-XX:+PrintJNIResolving`、`nm -D` / `readelf -d` / `ldd`、`LD_DEBUG=libs`、`strace -e openat` 看 `dlopen` 搜索路径、`hs_err_pid*.log` + `gdb` 看 native 栈。

---

## 11. 示例代码索引（完整工程在 `jni-demo/`）

```
jni-demo/
├── build.sh                                      # 一键构建 + 运行全部四路径
├── README.md                                     # 示例说明
├── generated/com_example_jni_NativeDemo.h        # javac -h 真实产物
├── jni/src/main/java/com/example/jni/NativeDemo.java   # 13 个 native 声明 + 9 组演示
├── jni/native/jnidemo.c                          # 完整 JNI 实现（约 300 行）
├── jna/JnaDemo.java                              # JNA 调 libc 与自有 .so
├── panama/{Probe,PanamaDemo}.java                # FFM API 探针 + downcall/upcall
└── bench/{JniBench,FfmBench}.java                # 调用开销基准
```

完整的编译与运行命令（环境自检、分步命令、底层验证 A~G）集中整理在 **第 14 节「完整命令清单」**，可直接复制执行。下面只保留 `build.sh` 里最关键的三步：

```bash
export JAVA_HOME=/opt/jdk/jdk-21.0.2

# 1) javac -h 生成头文件 + 编译 Java 类
javac -encoding UTF-8 -h build/include -d build/classes \
      jni/src/main/java/com/example/jni/NativeDemo.java

# 2) 编译共享库：必须 -fPIC -shared，两个 include 路径缺一不可
gcc -O2 -fPIC -shared -Wall -Wextra -pthread \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Ibuild/include \
    -o build/libjnidemo.so jni/native/jnidemo.c

# 3) 运行
java -Djava.library.path="$PWD/build" -cp build/classes com.example.jni.NativeDemo
```

**`-I$JAVA_HOME/include/linux` 不能省**：`jni.h` 会按平台包含 `jni_md.h`，它就在 `include/linux/`（Windows 是 `include/win32/`，macOS 是 `include/darwin/`）。少了它编译直接失败。`-pthread` 也不能省：本文用 `pthread_create` + `AttachCurrentThread`，`readelf -d` 实测 `.so` 依赖 `libpthread.so.0`。

`NativeDemo.java` 的 13 个 native 声明与它们的分工：

| 方法 | 演示的机制 |
| --- | --- |
| `add` | 按名解析、基本类型 |
| `registeredMultiply` | `RegisterNatives` 动态注册（无 `Java_...` 符号） |
| `reverse` / `stringInfo` | UTF-16 vs Modified UTF-8 |
| `sumArray` / `scaleArray` | pin-or-copy、`JNI_ABORT` / `0` 回写 |
| `sumArrayCritical` / `sumDirectBuffer` | 临界区、零拷贝直接内存 |
| `libraryInfo` | `GetVersion`、类型大小、`JNIEnv*` |
| `bumpAndGet` | `jobject`、`GetFieldID`、JNI 绕过访问控制 |
| `triggerCallback` | `CallIntMethod` + `ExceptionCheck` |
| `raiseIllegalArgument` | `ThrowNew` pending exception |
| `startNativeThread` | `NewGlobalRef` + `AttachCurrentThread` |

---

## 12. 在 11 服务器上的完整验证记录

**环境**（2026-12-02 实测）：

| 项 | 值 |
| --- | --- |
| 主机 | `192.168.1.11`，`Linux nas.kylinv10sp3.server01 4.19.90-52.70.v2207.ky10.x86_64` |
| OS | Kylin Linux Advanced Server V10 (Lance) / SP3 |
| JDK | OpenJDK 21.0.2 (`/opt/jdk/jdk-21.0.2`) |
| GCC | 7.3.0，GNU Make 4.3 |
| glibc | 2.28 |
| 工作目录 | `/opt/jni-demo` |

**`bash build.sh` 一次性结果（`BUILD_EXIT=0`）**：

```
[1/5] JNI    : 9 组检查全部通过（同步/字符串/数组/字段/回调/异常/原生线程）
[2/5] JNA    : getpid=14443 (与 JVM PID 一致), abs(-42)=42, strlen("JNA")=3, c_add=42
[3/5] Panama : strlen=18, abs(-1234)=1234, getpid=14487, c_add=42, qsort upcall -> [1,2,3,4,5]
[4/5] Bench  : Java 0.68 ns/op | JNI 11.54 ns/op (17.05x) | FFM 13.97 ns/op (13.12x)
[5/5] 产物   : libjnidemo.so 18K, 头文件 3.0K, 12 个 Java_... 符号 + JNI_OnLoad/OnUnload + c_add
             : 且没有 Java_..._registeredMultiply 符号
========== ALL CHECKS PASSED ==========
```

**底层证据**：

```
A) javap -p -v : 13 处 ACC_NATIVE；native 方法块只有 descriptor/flags，没有 Code 属性
B) javap -s    : (II)I / ([I)J / (Ljava/lang/String;I)I 描述符
C) -Xcheck:jni : 全程运行，grep warning|fatal|error 无输出（零告警）
D) 负向验证    : 不给 java.library.path -> UnsatisfiedLinkError + 完整调用栈
E) LD_LIBRARY_PATH 会被并入默认 java.library.path（实测可加载）
F) readelf -d  : NEEDED libpthread.so.0 / libc.so.6（不链接 libjvm）
G) 默认 java.library.path = /usr/java/packages/lib:/usr/lib64:/lib64:/lib:/usr/lib
```

原始输出归档：

- `docs/verification/jni-build-e2e.txt` —— 一键构建全量输出
- `docs/verification/jni-deep-evidence.txt` —— 上述 A~G 底层证据
- `jni-demo/generated/com_example_jni_NativeDemo.h` —— `javac -h` 真实产物

---

## 13. 怎么选：决策表与总结

| 你的情况 | 建议 |
| --- | --- |
| 新项目、JDK 22+、只调已有 C 库 | **Panama FFM**（类型安全、Arena 管内存、支持 upcall） |
| JDK 21 且能接受预览特性 | FFM，但锁死 `--enable-preview` 与 JDK 版本 |
| 需要 C 深度操作 Java 对象/回调/异常/线程附着 | **JNI**（只有它提供完整 `JNIEnv` 能力） |
| 已有大量 JNI 资产、极致热路径 | 保留 JNI，但把调用批量化、用 DirectBuffer |
| 快速调几个系统 API、脚本/工具/原型 | **JNA**，开发效率最高 |
| 无法控制 JDK 版本、需要兼容 JDK 8 | JNI 或 JNA |

**把整篇文章压缩成五句话**：

1. `native` 方法在 class 文件里只是 **一个 `ACC_NATIVE` 标志 + 一个描述符**，没有字节码；实现由 JVM 在运行时从 `.so` 里解析。
2. JVM 通过 `dlopen` 加载库，按 `Java_pkg_Class_method` **按名解析**，或由 `JNI_OnLoad` 的 `RegisterNatives` **动态注册**；解析结果缓存在方法元数据里。
3. 调用发生时，JVM 生成 **signature handler** 按 ABI 搬运参数、补上 `JNIEnv*` 与 `jclass/jobject`，把线程切到 `_thread_in_native` 再跳进 C；返回时检查 safepoint 与 pending exception。
4. `JNIEnv*` 是**线程局部的函数表**，`jobject` 是**GC 安全的间接句柄**；字符串是 Modified UTF-8，数组可能拷贝，异常是 pending 模型，原生线程要 `AttachCurrentThread` 且必须用 `JNI_OnLoad` 缓存的全局 jclass。
5. 跨边界调用约 **十几纳秒**且是 JIT 优化屏障，所以**少调用、批量传、零拷贝**；C 层崩溃会直接杀死 JVM，务必用 `-Xcheck:jni` 并严格管理引用。

> 本文所有结论都可复现：`git clone https://pa.master336.cn:3080/share/java-run-ccode.git` 后进入 `jni-demo/`，在装有 JDK 21 与 gcc 的 Linux 上执行 `bash build.sh` 即可（完整命令见第 14 节）。示例工程与博客在同一仓库交付。

---

## 14. 完整命令清单（可直接复制，11 服务器逐条实测）

> 本节把全文散落的编译 / 运行命令收拢成**一份可独立执行的清单**。所有命令都在 `192.168.1.11`（Kylin V10 SP3 / OpenJDK 21.0.2 / GCC 7.3.0 / glibc 2.28）上真实执行过；§14.4 与 `jni-demo/build.sh` **一一对应**（仅把脚本里的 `$ROOT` / `$JNA_JAR` 变量展开成直写路径，方便逐条复制执行），§14.5 的 A~G 与 `docs/verification/jni-deep-evidence.txt` 的采集命令对应。
>
> **约定**：以下命令均在 **`jni-demo/` 目录**下执行；`$JAVA_HOME` 按你的机器调整（实测为 `/opt/jdk/jdk-21.0.2`）；本机 Windows 没有 gcc，请在 Linux 上跑。所有路径用 `$PWD/build` 相对定位，换目录名不影响结果。

### 14.1 环境自检：先确认工具链齐备

```bash
export JAVA_HOME=/opt/jdk/jdk-21.0.2
export PATH="$JAVA_HOME/bin:$PATH"

cat /etc/os-release | head -4
uname -a
java -version                                     # openjdk 21.0.2
javac -version                                    # javac 21.0.2
ls "$JAVA_HOME/include/jni.h" "$JAVA_HOME/include/linux/jni_md.h"
gcc --version | head -1                            # gcc (GCC) 7.3.0
make --version | head -1
ldd --version | head -1                            # glibc 2.28
which nm readelf ldd
```

### 14.2 获取代码

```bash
git clone https://pa.master336.cn:3080/share/java-run-ccode.git
cd java-run-ccode/jni-demo
```

> 本次实测是把工程同步到服务器 `/opt/jni-demo` 后在该目录执行；`build.sh` 用 `$(dirname "$0")` 自定位，目录名不同不影响任何命令。

### 14.3 一键跑通（等价于 §14.4 的全部命令）

```bash
export JAVA_HOME=/opt/jdk/jdk-21.0.2
bash build.sh 2>&1 | tee verify.log
echo "BUILD_EXIT=${PIPESTATUS[0]}"
tail -3 verify.log                 # 期望：========== ALL CHECKS PASSED ==========
```

### 14.4 分步版：完整编译与运行命令

#### 14.4.1 目录与环境变量

```bash
export JAVA_HOME=/opt/jdk/jdk-21.0.2
export PATH="$JAVA_HOME/bin:$PATH"
export LC_ALL=C.UTF-8
mkdir -p build/classes build/include build/panama build/bench
```

#### 14.4.2 JNI：`javac -h` → `gcc -shared` → `java`

```bash
# 1) 生成 JNI 头文件 + 编译 Java 类（头文件即「按名解析」的符号清单）
javac -encoding UTF-8 -h build/include -d build/classes \
      jni/src/main/java/com/example/jni/NativeDemo.java

# 2) 查看真实产物
cat build/include/com_example_jni_NativeDemo.h

# 3) 编译共享库：-fPIC -shared 必需，两个 include 路径缺一不可，-pthread 供原生线程使用
gcc -O2 -fPIC -shared -Wall -Wextra -pthread \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Ibuild/include \
    -o build/libjnidemo.so jni/native/jnidemo.c

# 4) 检查导出符号（12 个 Java_... + JNI_OnLoad/OnUnload + c_add，没有 registeredMultiply）
nm -D build/libjnidemo.so | grep -E "Java_com_example|c_add|JNI_OnLoad|JNI_OnUnload" | sort

# 5) 运行：9 组检查
java -Djava.library.path="$PWD/build" -cp build/classes com.example.jni.NativeDemo
```

#### 14.4.3 JNA：纯 Java，不用写一行 C

```bash
curl -fsSL -o build/jna.jar \
    https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.15.0/jna-5.15.0.jar
javac -encoding UTF-8 -cp build/jna.jar -d build/classes jna/JnaDemo.java
java -cp "build/classes:build/jna.jar" -Ddemo.lib="$PWD/build/libjnidemo.so" JnaDemo
```

#### 14.4.4 Panama FFM：downcall + upcall（JDK 21 预览）

```bash
javac --enable-preview --release 21 -encoding UTF-8 -d build/panama panama/PanamaDemo.java
java --enable-preview --enable-native-access=ALL-UNNAMED \
     -Ddemo.lib="$PWD/build/libjnidemo.so" -cp build/panama PanamaDemo
```

#### 14.4.5 调用开销基准

```bash
javac -encoding UTF-8 -cp build/classes -d build/bench bench/JniBench.java
java -Djava.library.path="$PWD/build" -cp "build/classes:build/bench" bench.JniBench

javac --enable-preview --release 21 -encoding UTF-8 -d build/bench bench/FfmBench.java
java --enable-preview --enable-native-access=ALL-UNNAMED -cp build/bench bench.FfmBench
```

### 14.5 底层验证命令（对应 §12 的 A~G 证据）

```bash
# A) ACC_NATIVE 出现 13 次；native 方法块没有 Code 属性，普通方法有
javap -p -v -cp build/classes com.example.jni.NativeDemo > /tmp/javap.txt
grep -c "ACC_NATIVE" /tmp/javap.txt
sed -n '/public static native int add/,+6p' /tmp/javap.txt
sed -n '/public int onNativeEvent/,+4p' /tmp/javap.txt

# B) JNI 方法描述符
javap -s -p -cp build/classes com.example.jni.NativeDemo

# C) 官方 JNI 合规校验：应零告警
java -Xcheck:jni -Djava.library.path="$PWD/build" -cp build/classes \
     com.example.jni.NativeDemo 2>&1 | grep -iE "warning|fatal" \
     || echo "no -Xcheck:jni warnings"

# D) 负向验证：不给 java.library.path -> UnsatisfiedLinkError（此条「失败」才是预期）
java -cp build/classes com.example.jni.NativeDemo

# E) LD_LIBRARY_PATH 会被并入默认 java.library.path
LD_LIBRARY_PATH="$PWD/build" java -cp build/classes com.example.jni.NativeDemo | head -4

# F) ELF 动态依赖：只依赖 libc / libpthread，不链接 libjvm
readelf -d build/libjnidemo.so | grep NEEDED
ldd build/libjnidemo.so

# G) 默认 java.library.path 实际值
java -XshowSettings:properties -version 2>&1 | grep -A1 "java.library.path"
```

### 14.6 跑通的判据

| 命令组 | 期望结果 | 证据文件 |
| --- | --- | --- |
| §14.3 `build.sh` | `BUILD_EXIT=0` + `========== ALL CHECKS PASSED ==========` | `jni-build-e2e.txt` |
| §14.4.2 JNI | `=== ALL JNI CHECKS PASSED ===`；`add(3,4)=7`、`registeredMultiply(6,7)=42`、`sumArrayCritical=150`、C 回调 `=43`、C 抛异常被捕获 | 同上 |
| §14.4.3 JNA | `getpid` 与 JVM PID 一致、`abs(-42)=42`、`strlen=3`、`c_add=42` | 同上 |
| §14.4.4 FFM | `strlen=18`、`qsort` upcall → `[1, 2, 3, 4, 5]` | 同上 |
| §14.4.5 基准 | Java `0.68` / JNI `11.54` / FFM `13.97` ns/op（数量级参考，非 JMH） | 同上 |
| §14.4.2 符号表 | 12 个 `Java_...` 符号 + `JNI_OnLoad`/`JNI_OnUnload` + `c_add`，**无** `registeredMultiply` | 同上 |
| §14.5 C | `grep` 无匹配 → 打印 `no -Xcheck:jni warnings` | `jni-deep-evidence.txt` |
| §14.5 D | `java.lang.UnsatisfiedLinkError: no jnidemo in java.library.path` | 同上 |

原始输出归档在仓库 `docs/verification/`：`jni-build-e2e.txt`（一键构建全量输出）、`jni-deep-evidence.txt`（A~G 底层证据）、`jni-commands-e2e.txt`（**本节整份命令清单的复跑输出**，`BUILD_EXIT=0`，四路径与 A~G 全部通过）；`javac -h` 产物副本在 `jni-demo/generated/`。

### 14.7 清理与重新复现

```bash
rm -rf build
bash build.sh                 # 从零再跑一遍
```

三个最容易踩的前提：

1. `build.sh` 必须是 **LF 换行**（仓库 `.gitattributes` 已锁定 `*.sh text eol=lf`）；CRLF 在 Linux 上会报 `/bin/bash^M: bad interpreter`。
2. FFM 在 JDK 21 仍是预览特性，**编译和运行都要** `--enable-preview --release 21`，运行时另加 `--enable-native-access=ALL-UNNAMED`。
3. `gcc` 必须带 `-pthread`（本文用 `pthread_create` + `AttachCurrentThread`），且 `jni_md.h` 来自 `-I"$JAVA_HOME/include/linux"`（Windows 是 `include/win32/`，macOS 是 `include/darwin/`）。

---

## 附：常见坑速查

| 现象 | 根因 | 修复 |
| --- | --- | --- |
| `UnsatisfiedLinkError: no xxx in java.library.path` | 库不在搜索路径 | `-Djava.library.path` 或 `System.load(绝对路径)` |
| `UnsatisfiedLinkError: ... already loaded in another classloader` | 两个 ClassLoader 加载同一 `.so` | 库提到父加载器 / 用绝对路径 `System.load` |
| `UnsatisfiedLinkError: ... 找不到指定方法` | 签名/包名/长名不匹配，或漏了 `RegisterNatives` | 对照 `javac -h` 头文件，重载用长名 |
| 编译报 `jni_md.h: No such file` | 少了平台 include 目录 | 加 `-I$JAVA_HOME/include/linux` |
| C++ 里 `dlsym` 找不到符号 | C++ name mangling | 导出函数包 `extern "C"` |
| `local reference table overflow` | 循环里创建局部引用不释放 | `DeleteLocalRef` / `PushLocalFrame` |
| native 线程里 `FindClass` 返回 NULL | 用了 bootstrap loader | `JNI_OnLoad` 缓存 `NewGlobalRef` |
| 中文/emoji 乱码 | 把 Modified UTF-8 当标准 UTF-8 | 用 `GetStringChars`/`NewString` 或正确转换 |
| `hs_err_pid*.log` + SIGSEGV | C 层内存错误 | ASan、`-Xcheck:jni`、gdb 看 native 栈 |
| JDK 21 编译 FFM 报「预览功能」 | JEP 442 仍是 preview | `--enable-preview --release 21`（编译与运行都要） |
| FFM upcall 里 `get` 越界 | ADDRESS 参数 segment 无大小 | 先 `reinterpret(byteSize)` |
