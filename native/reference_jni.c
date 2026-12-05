/* The open reader of the reference data for Kotlin: the public pack,
 * expected_tj3.zfx, read by the engine's own reader (native/reference: tajweed/src/reference.c and zf_tajweed.h, API
 * version 5, vendored unchanged). It is compiled into libtajweedformer_jni, never into the Quran Lab Core: the Core
 * exports only qlc_* names and is opened RTLD_LOCAL, so nothing here can clash with it. Its natives are registered on
 * ai.quranlab.tajweedformer.ReferenceNative by JNI_OnLoad (core_jni.c); nothing new is exported. */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "zf_tajweed.h"

#define REF_CLASS "ai/quranlab/tajweedformer/ReferenceNative"

static ZfTajweedReference *ref_of(jlong h) { return (ZfTajweedReference *)(intptr_t)h; }

static void put_error(JNIEnv *env, jobjectArray err, const char *e) {
  if (!err || (*env)->GetArrayLength(env, err) <= 0) return;
  jstring s = (*env)->NewStringUTF(env, e ? e : "the table did not open");
  if (!s || (*env)->ExceptionCheck(env)) return; /* out of memory: the exception goes to the caller */
  (*env)->SetObjectArrayElement(env, err, 0, s);
  (*env)->DeleteLocalRef(env, s);
}

/* A table from a file: the handle, or 0 with err[0] set. [all]: ZF_TAJWEED_REFERENCE_ALL (every section kept and
 * checked). */
static jlong r_open(JNIEnv *env, jclass c, jstring path, jboolean all, jobjectArray err) {
  (void)c;
  const char *p = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
  if (!p) return 0;
  const char *e = NULL;
  ZfTajweedReference *r = zf_tajweed_reference_open_with(p, all ? ZF_TAJWEED_REFERENCE_ALL : 0u, &e);
  (*env)->ReleaseStringUTFChars(env, path, p);
  if (!r) put_error(env, err, e);
  return (jlong)(intptr_t)r;
}

/* The builder (43.4.2 step 4: the inflated bytes checked piece by piece): begin with the table's size. */
static jlong r_build_begin(JNIEnv *env, jclass c, jlong size, jboolean all) {
  (void)env;
  (void)c;
  if (size <= 0) return 0;
  return (jlong)(intptr_t)zf_tajweed_reference_build_begin((size_t)size, all ? ZF_TAJWEED_REFERENCE_ALL : 0u);
}

static jint r_build_put(JNIEnv *env, jclass c, jlong b, jbyteArray bytes, jint off, jint n) {
  (void)c;
  if (!b || !bytes || off < 0 || n < 0 || (jlong)off + n > (*env)->GetArrayLength(env, bytes)) return -1;
  jbyte *p = (*env)->GetPrimitiveArrayCritical(env, bytes, NULL);
  if (!p) return -1;
  const int r = zf_tajweed_reference_build_put((ZfTajweedReferenceBuilder *)(intptr_t)b, p + off, (size_t)n);
  (*env)->ReleasePrimitiveArrayCritical(env, bytes, p, JNI_ABORT);
  return r;
}

/* The table the builder made (the builder is freed either way): the handle, or 0 with err[0] set. */
static jlong r_build_end(JNIEnv *env, jclass c, jlong b, jobjectArray err) {
  (void)c;
  if (!b) return 0;
  const char *e = NULL;
  ZfTajweedReference *r = zf_tajweed_reference_build_end((ZfTajweedReferenceBuilder *)(intptr_t)b, &e);
  if (!r) put_error(env, err, e);
  return (jlong)(intptr_t)r;
}

static void r_build_abort(JNIEnv *env, jclass c, jlong b) {
  (void)env;
  (void)c;
  if (b) zf_tajweed_reference_build_abort((ZfTajweedReferenceBuilder *)(intptr_t)b);
}

static void r_close(JNIEnv *env, jclass c, jlong h) {
  (void)env;
  (void)c;
  if (h) zf_tajweed_reference_close(ref_of(h));
}

/* The SHA-256 (32 bytes) of the tokens.txt the table's ids are of. */
static jbyteArray r_tokens(JNIEnv *env, jclass c, jlong h) {
  (void)c;
  const unsigned char *t = h ? zf_tajweed_reference_tokens_sha256(ref_of(h)) : NULL;
  if (!t) return NULL;
  jbyteArray a = (*env)->NewByteArray(env, 32);
  if (a) (*env)->SetByteArrayRegion(env, a, 0, 32, (const jbyte *)t);
  return a;
}

/* An ayah's units (the word bar between words) and, per unit, its word: [units..., words...], or null. */
static jintArray r_units(JNIEnv *env, jclass c, jlong h, jint surah, jint ayah) {
  (void)c;
  const int *u = NULL, *w = NULL;
  int nw = 0;
  const int n = h ? zf_tajweed_reference_units(ref_of(h), surah, ayah, &u, &w, &nw) : -1;
  if (n < 0) return NULL;
  jintArray a = (*env)->NewIntArray(env, 2 * n);
  if (!a) return NULL;
  if (n > 0) {
    (*env)->SetIntArrayRegion(env, a, 0, n, (const jint *)u);
    (*env)->SetIntArrayRegion(env, a, n, n, (const jint *)w);
  }
  return a;
}

/* The ayah's record in the canonical JSON of 43.5.4 (zf_tajweed_reference_ayah_json), or null: an ayah the table does
 * not have, or a table opened without ZF_TAJWEED_REFERENCE_ALL. */
static jstring r_ayah_json(JNIEnv *env, jclass c, jlong h, jint surah, jint ayah) {
  (void)c;
  if (!h) return NULL;
  const long n = zf_tajweed_reference_ayah_json(ref_of(h), surah, ayah, NULL, 0);
  if (n < 0) return NULL;
  char *buf = (char *)malloc((size_t)n + 1);
  if (!buf) return NULL;
  const long m = zf_tajweed_reference_ayah_json(ref_of(h), surah, ayah, buf, (size_t)n + 1);
  jstring s = m == n ? (*env)->NewStringUTF(env, buf) : NULL;
  free(buf);
  return s;
}

/* The wajh names in id order (from 1). */
static jobjectArray r_names(JNIEnv *env, jclass c, jlong h) {
  (void)c;
  const int n = h ? zf_tajweed_reference_name_count(ref_of(h)) : 0;
  jclass sc = (*env)->FindClass(env, "java/lang/String");
  if (!sc) return NULL;
  jobjectArray a = (*env)->NewObjectArray(env, n > 0 ? n : 0, sc, NULL);
  if (!a) return NULL;
  for (int i = 0; i < n; ++i) {
    const char *s = zf_tajweed_reference_name(ref_of(h), i + 1);
    jstring js = (*env)->NewStringUTF(env, s ? s : "");
    if (!js || (*env)->ExceptionCheck(env)) return NULL; /* out of memory: the exception goes to the caller */
    (*env)->SetObjectArrayElement(env, a, i, js);
    (*env)->DeleteLocalRef(env, js);
  }
  (*env)->DeleteLocalRef(env, sc);
  return a;
}

static const JNINativeMethod REF_METHODS[] = {
    {"open", "(Ljava/lang/String;Z[Ljava/lang/String;)J", (void *)r_open},
    {"buildBegin", "(JZ)J", (void *)r_build_begin},
    {"buildPut", "(J[BII)I", (void *)r_build_put},
    {"buildEnd", "(J[Ljava/lang/String;)J", (void *)r_build_end},
    {"buildAbort", "(J)V", (void *)r_build_abort},
    {"close", "(J)V", (void *)r_close},
    {"tokensSha256", "(J)[B", (void *)r_tokens},
    {"units", "(JII)[I", (void *)r_units},
    {"ayahJson", "(JII)Ljava/lang/String;", (void *)r_ayah_json},
    {"names", "(J)[Ljava/lang/String;", (void *)r_names},
};

/* Called by JNI_OnLoad: 0, or -1 when the class or a method is missing. */
int tj_register_reference(JNIEnv *env) {
  jclass c = (*env)->FindClass(env, REF_CLASS);
  if (!c) return -1;
  return (*env)->RegisterNatives(env, c, REF_METHODS, (jint)(sizeof REF_METHODS / sizeof REF_METHODS[0])) == 0 ? 0 : -1;
}
