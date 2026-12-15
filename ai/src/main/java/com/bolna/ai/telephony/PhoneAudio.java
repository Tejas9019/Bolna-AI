package com.bolna.ai.telephony;

import java.util.Arrays;

final class PhoneAudio {
    private PhoneAudio() {}

    // OpenAI returns signed 24 kHz little-endian PCM. Twilio needs headerless 8 kHz G.711.
    static byte[] mulaw(byte[] pcm, int leadingPauseMs) {
        int silent = leadingPauseMs * 8;
        int frames = pcm.length / 2;
        byte[] result = new byte[silent + frames / 3];
        Arrays.fill(result, 0, silent, (byte) 0xff);
        for (int index = 0; index < frames / 3; index++) {
            int offset = index * 6;
            int sample = (sample(pcm, offset) + 2 * sample(pcm, offset + 2) + sample(pcm, offset + 4)) / 4;
            result[silent + index] = encode(sample);
        }
        return result;
    }

    private static int sample(byte[] pcm, int offset) {
        return (short) ((pcm[offset] & 0xff) | pcm[offset + 1] << 8);
    }

    private static byte encode(int sample) {
        int sign = sample < 0 ? 0x80 : 0;
        int magnitude = Math.min(Math.abs(sample), 32635) + 132;
        int exponent = 24 - Integer.numberOfLeadingZeros(magnitude);
        int mantissa = (magnitude >> (exponent + 3)) & 0xf;
        return (byte) ~(sign | exponent << 4 | mantissa);
    }
}
