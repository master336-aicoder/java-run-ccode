#!/usr/bin/env bash
# One-shot build + run for all four Java<->C paths.
# Verified on: Kylin V10 SP3 (Linux 4.19, x86_64), GCC 7.3.0, OpenJDK 21.0.2.
#
#   ./build.sh
#
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-/opt/jdk/jdk-21.0.2}"
export PATH="$JAVA_HOME/bin:$PATH"
export LC_ALL=C.UTF-8

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"
mkdir -p build/classes build/include build/panama build/bench

echo "========== [1/5] JNI: javac -h -> gcc -shared -> java =========="
javac -encoding UTF-8 -h build/include -d build/classes \
    jni/src/main/java/com/example/jni/NativeDemo.java
gcc -O2 -fPIC -shared -Wall -Wextra -pthread \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Ibuild/include \
    -o build/libjnidemo.so jni/native/jnidemo.c
java -Djava.library.path="$ROOT/build" -cp build/classes com.example.jni.NativeDemo

echo "========== [2/5] JNA: pure Java, no C glue =========="
JNA_JAR="$ROOT/build/jna.jar"
if [ ! -f "$JNA_JAR" ]; then
    curl -fsSL -o "$JNA_JAR" \
        https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.15.0/jna-5.15.0.jar
fi
javac -encoding UTF-8 -cp "$JNA_JAR" -d build/classes jna/JnaDemo.java
java -cp "build/classes:$JNA_JAR" -Ddemo.lib="$ROOT/build/libjnidemo.so" JnaDemo

echo "========== [3/5] Panama FFM: downcall + upcall (JDK 21 preview) =========="
javac --enable-preview --release 21 -encoding UTF-8 -d build/panama panama/PanamaDemo.java
java --enable-preview --enable-native-access=ALL-UNNAMED \
    -Ddemo.lib="$ROOT/build/libjnidemo.so" -cp build/panama PanamaDemo

echo "========== [4/5] Call-overhead benchmark =========="
javac -encoding UTF-8 -cp build/classes -d build/bench bench/JniBench.java
java -Djava.library.path="$ROOT/build" -cp "build/classes:build/bench" bench.JniBench
javac --enable-preview --release 21 -encoding UTF-8 -d build/bench bench/FfmBench.java
java --enable-preview --enable-native-access=ALL-UNNAMED -cp build/bench bench.FfmBench

echo "========== [5/5] Artifacts & exported symbols =========="
ls -lh build/libjnidemo.so build/include/com_example_jni_NativeDemo.h
echo "--- JNI name-based symbols + JNI_OnLoad + plain C ABI ---"
nm -D build/libjnidemo.so | grep -E "Java_com_example|c_add|JNI_OnLoad|JNI_OnUnload" | sort
echo "--- NOTE: there is NO Java_..._registeredMultiply symbol (RegisterNatives) ---"
echo "========== ALL CHECKS PASSED =========="
