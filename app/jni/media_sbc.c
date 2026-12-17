// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <sbc.h>
#include <stdint.h>
#include <stdlib.h>

JNIEXPORT jlong JNICALL Java_dev_idroid_panel_MediaSink_create(JNIEnv *env, jclass cls) {
  (void)env;
  (void)cls;
  sbc_t *decoder = calloc(1, sizeof *decoder);
  if (!decoder || sbc_init(decoder, 0)) {
    free(decoder);
    return 0;
  }
  decoder->endian = SBC_LE;
  return (jlong)(uintptr_t)decoder;
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_MediaSink_release(JNIEnv *env, jclass cls, jlong handle) {
  (void)env;
  (void)cls;
  sbc_t *decoder = (sbc_t *)(uintptr_t)handle;
  if (!decoder) return;
  sbc_finish(decoder);
  free(decoder);
}

JNIEXPORT jbyteArray JNICALL Java_dev_idroid_panel_MediaSink_decode(JNIEnv *env, jclass cls, jlong handle,
                                                                    jbyteArray input, jint offset,
                                                                    jint frames, jint rate) {
  (void)cls;
  sbc_t *decoder = (sbc_t *)(uintptr_t)handle;
  int length = (*env)->GetArrayLength(env, input);
  if (!decoder || length > 2048 || offset < 0 || offset >= length || frames < 1 || frames > 15) return NULL;
  uint8_t data[2048], pcm[15 * 512];
  (*env)->GetByteArrayRegion(env, input, 0, length, (jbyte *)data);
  if ((*env)->ExceptionCheck(env)) return NULL;
  size_t total = 0;
  while (frames--) {
    if (length - offset < 4 || data[offset] != 0x9c || (data[offset + 1] >> 6) != (rate == 48000 ? 3 : 2) ||
        !(data[offset + 1] & 12))
      return NULL;
    size_t written = 0;
    ssize_t consumed =
        sbc_decode(decoder, data + offset, length - offset, pcm + total, sizeof pcm - total, &written);
    if (consumed <= 0 || consumed > length - offset || !written || written > 512) return NULL;
    offset += consumed;
    total += written;
  }
  if (offset != length) return NULL;
  jbyteArray result = (*env)->NewByteArray(env, total);
  if (result) (*env)->SetByteArrayRegion(env, result, 0, total, (jbyte *)pcm);
  return result;
}
