// Small JNI helpers shared by the live captions bridges.
#pragma once
#include <cstdint>
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vector>
#include <string>

namespace lc {

// Reads a whole file. Returns false (and fills err) when it cannot be read.
inline bool readFile(const char *path, std::vector<uint8_t> &out, std::string &err) {
    FILE *f = fopen(path, "rb");
    if (!f) { err = std::string("cannot open ") + path; return false; }
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); err = "seek failed"; return false; }
    long size = ftell(f);
    if (size < 0) { fclose(f); err = "tell failed"; return false; }
    rewind(f);
    out.resize(static_cast<size_t>(size));
    size_t got = size > 0 ? fread(out.data(), 1, out.size(), f) : 0;
    fclose(f);
    if (got != out.size()) { err = "short read"; return false; }
    return true;
}

// Path string from Java (modified UTF-8 is fine for file paths on Android).
class JString {
  public:
    JString(JNIEnv *env, jstring s) : env_(env), s_(s), c_(s ? env->GetStringUTFChars(s, nullptr) : nullptr) {}
    ~JString() { if (c_) env_->ReleaseStringUTFChars(s_, c_); }
    const char *get() const { return c_; }
    JString(const JString &) = delete;
    JString &operator=(const JString &) = delete;
  private:
    JNIEnv *env_;
    jstring s_;
    const char *c_;
};

// Real UTF-8 bytes as a Java byte[]: NewStringUTF expects modified UTF-8, which differs for
// characters outside the BMP, so the Kotlin side decodes the bytes itself.
inline jbyteArray utf8Bytes(JNIEnv *env, const char *s) {
    if (!s) return nullptr;
    jsize n = static_cast<jsize>(strlen(s));
    jbyteArray arr = env->NewByteArray(n);
    if (arr && n > 0) env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte *>(s));
    return arr;
}

inline void throwIllegalState(JNIEnv *env, const std::string &msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) env->ThrowNew(cls, msg.c_str());
}

}  // namespace lc
