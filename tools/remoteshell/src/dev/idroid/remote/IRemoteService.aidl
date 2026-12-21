// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.remote;

// Runs in Shizuku's shell process: the one place a command executed here has adb's identity.
interface IRemoteService {
    String run(String command);
}
