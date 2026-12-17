// SPDX-License-Identifier: GPL-3.0-or-later
// Bluetooth Core Vol 4 Part B, Linux usbfs asynchronous isochronous API.
#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/ioctl.h>

enum { RX_COUNT = 4, COUNT = 8, FRAMES = 16 };
struct slot {
  struct usbdevfs_urb *urb;
  uint8_t data[FRAMES * 63];
  int pending;
};

static int submit(int fd, struct slot *slot, int endpoint, int bytes, int mtu) {
  struct usbdevfs_urb *u = slot->urb;
  u->type = USBDEVFS_URB_TYPE_ISO;
  u->endpoint = endpoint;
  u->flags = USBDEVFS_URB_ISO_ASAP;
  u->buffer = slot->data;
  u->buffer_length = bytes;
  u->number_of_packets = (bytes + mtu - 1) / mtu;
  for (int i = 0; i < u->number_of_packets; ++i) {
    u->iso_frame_desc[i].length = bytes > mtu ? mtu : bytes;
    bytes -= mtu;
  }
  if (ioctl(fd, USBDEVFS_SUBMITURB, u) < 0) return errno;
  slot->pending = 1;
  return 0;
}

JNIEXPORT jint JNICALL Java_dev_idroid_panel_UsbVoice_00024Stream_pump(JNIEnv *env, jobject self, jint fd,
                                                                       jint rx, jint tx, jint mtu) {
  if (mtu != 17 && mtu != 63) return EINVAL;
  jclass cls = (*env)->GetObjectClass(env, self);
  if (!cls) return EINVAL;
  jmethodID running = (*env)->GetMethodID(env, cls, "running", "()Z");
  if (!running) return EINVAL;
  jmethodID next = (*env)->GetMethodID(env, cls, "nextPacket", "()[B");
  if (!next) return EINVAL;
  jmethodID receive = (*env)->GetMethodID(env, cls, "receive", "([B)V");
  if (!receive) return EINVAL;

  struct slot slots[COUNT] = {0};
  int error = 0;
  for (int i = 0; i < COUNT; ++i) {
    slots[i].urb = calloc(1, sizeof(struct usbdevfs_urb) + FRAMES * sizeof(struct usbdevfs_iso_packet_desc));
    if (!slots[i].urb) {
      error = ENOMEM;
      goto done;
    }
  }
  while ((*env)->CallBooleanMethod(env, self, running)) {
    if ((*env)->ExceptionCheck(env)) break;
    for (int i = 0; i < COUNT; ++i) {
      struct slot *s = slots + i;
      if (s->pending) continue;
      int length = mtu == 17 ? 3 * mtu : mtu;
      if (i >= RX_COUNT) {
        jbyteArray bytes = (*env)->CallObjectMethod(env, self, next);
        if ((*env)->ExceptionCheck(env)) goto done;
        if (!bytes) break;
        length = (*env)->GetArrayLength(env, bytes);
        if (length < 3 || length > 258) {
          error = EINVAL;
          goto done;
        }
        (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)s->data);
        (*env)->DeleteLocalRef(env, bytes);
        if ((*env)->ExceptionCheck(env)) goto done;
      }
      error = submit(fd, s, i < RX_COUNT ? rx : tx, length, mtu);
      if (error) goto done;
    }
    struct usbdevfs_urb *u = NULL;
    if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &u) < 0) {
      if (errno == EINTR) continue;
      if (errno != EAGAIN) {
        error = errno;
        break;
      }
      struct pollfd p = {.fd = fd, .events = POLLOUT};
      if (poll(&p, 1, 2) < 0 && errno != EINTR) {
        error = errno;
        break;
      }
      if (p.revents & (POLLHUP | POLLERR | POLLNVAL)) {
        error = ENODEV;
        break;
      }
      continue;
    }
    int i = 0;
    while (i < COUNT && slots[i].urb != u) ++i;
    if (i == COUNT || !slots[i].pending) {
      error = EPROTO;
      break;
    }
    slots[i].pending = 0;
    if (u->status) {
      error = -u->status;
      break;
    }
    for (int j = 0; j < u->number_of_packets; ++j) {
      struct usbdevfs_iso_packet_desc *d = &u->iso_frame_desc[j];
      if (d->status || d->actual_length > d->length) {
        error = EIO;
        goto done;
      }
      if (i >= RX_COUNT || !d->actual_length) continue;
      jbyteArray bytes = (*env)->NewByteArray(env, d->actual_length);
      if (!bytes) goto done;
      (*env)->SetByteArrayRegion(env, bytes, 0, d->actual_length, (jbyte *)(slots[i].data + j * mtu));
      if (!(*env)->ExceptionCheck(env)) (*env)->CallVoidMethod(env, self, receive, bytes);
      (*env)->DeleteLocalRef(env, bytes);
      if ((*env)->ExceptionCheck(env)) goto done;
    }
  }
done:
  // This fd is exclusive to the stream. Java closes it immediately on return.
  for (int i = 0; i < COUNT; ++i) {
    if (slots[i].pending) ioctl(fd, USBDEVFS_DISCARDURB, slots[i].urb);
    free(slots[i].urb);
  }
  return error;
}
