# Java 调用 C 接口 / native 方法工作原理 —— 可运行示例

配合根目录技术博客 `Java调用C接口与native方法工作原理-深度科普.md` 使用的示例工程。**全部代码在麒麟 V10 SP3 验证服务器（192.168.1.11）上真实编译运行通过**：OpenJDK 21.0.2 + GCC 7.3.0 + glibc 2.28。

## 目录

```
jni-demo/
├── build.sh                         # 服务器端一键构建 + 运行全部示例
├── jni/
│   ├── src/main/java/com/example/jni/NativeDemo.java   # 9 组 native 方法 + main
│   └── native/jnidemo.c                               # 完整 JNI 实现（含动态注册、线程附着）
├── jna/JnaDemo.java                 # JNA：纯 Java 调 libc 与自有 .so
├── panama/
│   ├── Probe.java                   # JDK 21 FFM API 探针（确认签名用）
│   └── PanamaDemo.java              # FFM：downcall / libraryLookup / qsort upcall
└── bench/
    ├── JniBench.java                # Java 调用 vs JNI 调用开销
    └── FfmBench.java                # Java 调用 vs FFM downcall 开销
```

## 一键运行

```bash
scp -r jni-demo root@192.168.1.11:/opt/
ssh root@192.168.1.11 'cd /opt/jni-demo && bash build.sh'
```

或在任意 Linux（JDK 21 + gcc）上：

```bash
export JAVA_HOME=/path/to/jdk-21
bash build.sh
```

`build.sh` 依次执行：

1. `javac -h` 生成 `build/include/com_example_jni_NativeDemo.h`，`gcc -fPIC -shared` 产出 `build/libjnidemo.so`，`java -Djava.library.path` 运行 9 组 JNI 检查；
2. 下载 JNA 5.15.0，编译运行 `JnaDemo`；
3. 以 `--enable-preview --release 21` 编译运行 `PanamaDemo`（downcall + qsort upcall）；
4. 运行两个调用开销基准；
5. 打印产物与 `nm -D` 导出符号，验证 `registeredMultiply` 没有 `Java_...` 符号（动态注册）。

## 覆盖的机制

| 机制 | 代码位置 |
| --- | --- |
| class 文件 `ACC_NATIVE` / 头文件生成 | `NativeDemo.java` 的 `native` 声明 + `build/include/*.h` |
| 按名解析 `Java_pkg_Class_method` | `Java_com_example_jni_NativeDemo_add` |
| `JNI_OnLoad` / `RegisterNatives` 动态注册 | `jnidemo.c` 末尾 + `impl_multiply` |
| `JNIEnv*` 函数表 / 版本协商 | `libraryInfo()` 中的 `GetVersion()` |
| 字符串 UTF-16 vs Modified UTF-8 | `reverse()` / `stringInfo()` |
| 数组 pin-or-copy / critical / DirectBuffer | `sumArray` / `scaleArray` / `sumArrayCritical` / `sumDirectBuffer` |
| 对象字段与实例方法 `jobject` | `bumpAndGet()` |
| C 回调 Java / C 抛 Java 异常 | `triggerCallback()` / `raiseIllegalArgument()` |
| 局部引用 / 全局引用 / 跨线程 `AttachCurrentThread` | `startNativeThread()` + `JNI_OnLoad` 缓存全局 jclass |
| JNA 动态代理 + libffi | `JnaDemo.java` |
| Panama FFM downcall / upcall / Arena | `PanamaDemo.java` |

## 注意事项

- `System.loadLibrary("jnidemo")` 在 Linux 上找 `libjnidemo.so`；用 `-Djava.library.path` 指定目录，不要依赖 `LD_LIBRARY_PATH` 的隐式行为。
- JDK 21 的 FFM API 仍是**预览特性**，必须同时加 `--enable-preview --release 21`（编译）与 `--enable-preview`（运行）；`--enable-native-access=ALL-UNNAMED` 只用于消除告警。
- 基准数字只反映数量级：JIT 内联、预热、CPU 频率都会影响结果，不是严格的 JMH 基准。
- C 层任何野指针/SIGSEGV 都会直接终止整个 JVM（不会变成 Java 异常），生产代码必须用 `-Xcheck:jni`、`hs_err_pid*.log` 与 ASan 辅助排查。
