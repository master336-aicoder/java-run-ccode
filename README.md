# java-run-ccode · Java 调用 C 与 native 方法工作原理

> 一份**在真实 Linux 服务器上编译、运行、逐条验证过**的 Java ↔ C 互操作示例工程，配套一篇从 `ACC_NATIVE` 讲到底的深度科普博客。

仓库地址：`https://pa.master336.cn:3080/share/java-run-ccode.git`

---

## 1. 这个仓库里有什么

| 内容 | 路径 |
| --- | --- |
| 深度科普博客（14 章 + 附录，含完整核心源码与逐段解释） | [`Java调用C接口与native方法工作原理-深度科普.md`](./Java调用C接口与native方法工作原理-深度科普.md) |
| 可运行示例工程（`bash build.sh` 一键跑通四条路径） | [`jni-demo/`](./jni-demo/) |
| 原始验证输出 | [`docs/verification/`](./docs/verification/) |

覆盖四条路径：

- **JNI**：按名解析、`RegisterNatives` 动态注册、`JNIEnv*` 函数表、局部/全局引用与 GC、Modified UTF-8、数组 pin-or-copy、`GetFieldID`、C 回调 Java、C 抛异常、`pthread` + `AttachCurrentThread`、`JNI_OnLoad`/`JNI_OnUnload`。共 13 个 native 方法、9 组运行检查。
- **JNA 5.15.0**：纯 Java 调 libc 与自有 `.so`，不写一行 C 胶水。
- **Project Panama FFM**（JDK 21 预览，JEP 442）：downcall 调 `strlen`/`abs`/`getpid`/自有 `.so`，upcall 把 Java 比较器传给 libc `qsort`。
- **调用开销基准**：Java 静态调用 / JNI / FFM downcall 的 ns/op 对比。

## 2. 环境要求

| 项 | 实测值 |
| --- | --- |
| OS | Kylin Linux Advanced Server V10 (Lance) SP3，内核 4.19，x86_64 |
| JDK | OpenJDK 21.0.2（需 `javac -h`、`include/jni.h`、`include/linux/jni_md.h`） |
| GCC | 7.3.0（需 `-fPIC -shared -pthread`） |
| glibc | 2.28 |
| 工具 | `nm` / `readelf` / `ldd` / `make`，GNU Make 4.3 |
| 网络 | 首次运行 JNA 会从 Maven Central 下载 `jna-5.15.0.jar` |

> JDK 21 的 FFM 仍是**预览特性**：编译与运行都必须带 `--enable-preview --release 21`，运行时另加 `--enable-native-access=ALL-UNNAMED`。

## 3. 快速开始

```bash
git clone https://pa.master336.cn:3080/share/java-run-ccode.git
cd java-run-ccode/jni-demo
export JAVA_HOME=/opt/jdk/jdk-21.0.2      # 改成你的 JDK 21 安装路径
bash build.sh 2>&1 | tee verify.log
echo "BUILD_EXIT=${PIPESTATUS[0]}"
```

期望结尾：

```
========== ALL CHECKS PASSED ==========
```

**全部编译与运行命令**（环境自检、JNI / JNA / FFM / 基准分步命令、底层验证 A~G、判据表、清理复现）集中在**博客第 14 节「完整命令清单」**，与 `jni-demo/build.sh` 一一对应（脚本里的 `$ROOT` / `$JNA_JAR` 变量已展开成直写路径，方便逐条复制），且已在 11 服务器上逐条实跑。

## 4. 目录结构

```
.
├── README.md
├── Java调用C接口与native方法工作原理-深度科普.md   # 14 章深度博客，第 14 节为完整命令清单
├── docs/verification/
│   ├── jni-build-e2e.txt         # build.sh 全量输出
│   ├── jni-deep-evidence.txt     # A~G 底层证据
│   └── jni-commands-e2e.txt      # 第 14 节命令清单的复跑输出
├── jni-demo/
│   ├── build.sh                  # 一键构建 + 运行全部四路径
│   ├── README.md
│   ├── generated/com_example_jni_NativeDemo.h   # javac -h 真实产物
│   ├── jni/src/main/java/com/example/jni/NativeDemo.java
│   ├── jni/native/jnidemo.c       # 完整 JNI 实现
│   ├── jna/JnaDemo.java
│   ├── panama/{Probe,PanamaDemo}.java
│   └── bench/{JniBench,FfmBench}.java
├── .gitignore
└── .gitattributes                # 锁定 *.sh / *.c / *.h 为 LF
```

## 5. 实测结论（麒麟 V10 SP3 / `192.168.1.11`）

| 检查 | 结果 |
| --- | --- |
| `bash build.sh` | `BUILD_EXIT=0`，四路径全部 `ALL CHECKS PASSED` |
| JNI | `add(3,4)=7`、`registeredMultiply(6,7)=42`、字符串 UTF-16/Modified UTF-8、数组回写 `[10,20,30,40,50]`、Critical/DirectBuffer `150`、字段 `counter=11`、C 回调 `43`、C 抛 `IllegalArgumentException` 被捕获、原生线程回调成功 |
| JNA | `getpid` = JVM PID、`abs(-42)=42`、`strlen=3`、`c_add=42` |
| Panama FFM | `strlen=18`、`abs(-1234)=1234`、`c_add=42`、`qsort` upcall → `[1,2,3,4,5]` |
| 调用开销 | Java `0.68` / JNI `11.54`（17×） / FFM `13.97`（13×） ns/op |
| 底层证据 | `javap -v` 13 处 `ACC_NATIVE` 且无 `Code` 属性；`-Xcheck:jni` 零告警；`nm -D` 无 `registeredMultiply` 符号；`readelf -d` 仅依赖 libc/libpthread |
| 负向验证 | 不给 `java.library.path` 复现 `UnsatisfiedLinkError` |

> 基准数字只代表数量级，非 JMH 严谨测量。

## 6. 复现与排错

- 全部命令见博客第 14 节；清理后重跑：`rm -rf jni-demo/build && bash jni-demo/build.sh`。
- `build.sh` 必须是 **LF 换行**（`.gitattributes` 已锁定），CRLF 在 Linux 上会报 `/bin/bash^M: bad interpreter`。
- `gcc` 不能省 `-I$JAVA_HOME/include/linux`（否则找不到 `jni_md.h`），也不能省 `-pthread`。
- 常见坑速查表见博客末尾「附：常见坑速查」。

## 7. 约定

- 仓库**不含任何 API Key、服务器密码或连接脚本**；示例只调用本机 libc、自有 `.so` 与 Maven Central 的公开 jar。
- `.gitignore` 排除 `build/` 产物、`*.class` / `*.jar`、`*.log`、IDE 与本地环境文件。
- 源码与博客中的命令、输出均来自真实执行，未做美化改写。
