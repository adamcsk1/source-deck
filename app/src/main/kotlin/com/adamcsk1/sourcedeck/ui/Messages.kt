package com.adamcsk1.sourcedeck.ui

import com.adamcsk1.sourcedeck.control.Problem

fun Problem.message() = when (this) {
    Problem.ADDRESS -> "Enter a private IPv4 address, for example 192.168.1.20."
    Problem.STORAGE -> "Could not read or save TV settings. Try pairing again."
    Problem.UNREACHABLE -> "Check the TV is on, on the same network, and allows mobile TV control."
    Problem.CERTIFICATE -> "Could not verify the TV. Check its address before pairing again."
    Problem.PAIRING -> "Pairing failed. Accept the request on your LG TV."
    Problem.INPUTS -> "The TV did not return its inputs. Try refreshing the connection."
    Problem.SWITCH -> "Could not switch inputs. Check the device and try again."
    Problem.TIMEOUT -> "The TV did not confirm the change. Press OK to return."
    Problem.SCREEN_OFF -> "Could not turn off the screen. Try pairing again in Settings."
    Problem.SCREEN_ON -> "Could not wake the screen. Press OK to retry or use the LG remote."
    Problem.SCREEN_TIMEOUT -> "No response from the TV. Press OK to turn the screen on."
}
