// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.media.*;
import java.util.concurrent.ArrayBlockingQueue;

// Decode the guest media stream only while the matching physical device
// is the active Android stereo output. Never fall back to the speaker.
final class MediaSink implements Avdtp.Output {
  private static native long create();
  private static native void release(long decoder);
  private static native byte[] decode(long decoder, byte[] rtp, int offset, int frames, int rate);
  private final AudioManager audio;
  private final String address;
  private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(16);
  private Thread worker;
  MediaSink(AudioManager audio, String address) {
    this.audio = audio;
    this.address = address;
  }
  private AudioDeviceInfo device() {
    for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
      if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && address.equalsIgnoreCase(d.getAddress()))
        return d;
    return null;
  }
  public boolean available() {
    return device() != null;
  }
  public boolean start(int rate) {
    stop();
    AudioDeviceInfo d = device();
    if (d == null) {
      android.util.Log.w("iDroidBLE", "no A2DP output for " + address);
      return false;
    }
    try {
      System.loadLibrary("idroidsbc");
    } catch (UnsatisfiedLinkError e) {
      android.util.Log.w("iDroidBLE", "no SBC decoder", e);
      return false;
    }
    worker = new Thread(() -> play(d, rate), "bt-media");
    worker.start();
    return true;
  }
  public void packet(byte[] p) {
    if (worker != null && !queue.offer(p)) {
      queue.poll();
      queue.offer(p);
    }
  }
  public void stop() {
    if (worker != null)
      worker.interrupt();
    worker = null;
    queue.clear();
  }
  private void play(AudioDeviceInfo d, int rate) {
    long decoder = create();
    if (decoder == 0)
      return;
    AudioTrack track = null;
    try {
      track = new AudioTrack.Builder()
                  .setAudioAttributes(new AudioAttributes.Builder()
                                          .setUsage(AudioAttributes.USAGE_MEDIA)
                                          .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                          .build())
                  .setAudioFormat(new AudioFormat.Builder()
                                      .setSampleRate(rate)
                                      .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                      .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                      .build())
                  .setBufferSizeInBytes(Math.max(rate / 3, AudioTrack.getMinBufferSize(rate, 12, 2)))
                  .build();
      if (!track.setPreferredDevice(d))
        return;
      boolean playing = false;
      while (!Thread.interrupted()) {
        byte[] rtp = queue.take();
        int pos = Avdtp.payload(rtp);
        if (pos < 0)
          continue;
        byte[] pcm = decode(decoder, rtp, pos + 1, rtp[pos] & 15, rate);
        if (pcm == null)
          continue;
        if (!playing) {
          track.play();
          playing = true;
        }
        AudioDeviceInfo routed = track.getRoutedDevice();
        if (routed == null || routed.getId() != d.getId())
          continue;
        for (int at = 0; at < pcm.length;) {
          int n = track.write(pcm, at, pcm.length - at);
          if (n <= 0)
            return;
          at += n;
        }
      }
    } catch (InterruptedException ignored) {
    } catch (RuntimeException e) {
      android.util.Log.w("iDroidBLE", "Media output stopped", e);
    } finally {
      if (track != null)
        track.release();
      release(decoder);
    }
  }
}
