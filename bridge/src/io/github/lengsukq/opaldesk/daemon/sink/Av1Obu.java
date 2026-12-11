package io.github.lengsukq.opaldesk.daemon.sink;

/** Bounded scanner for AV1 low-overhead OBUs (no frame copies). */
final class Av1Obu {
    private Av1Obu() {}

    static boolean hasSequenceHeader(byte[] data, int length) {
        return sequenceRange(data, length) != null;
    }

    static boolean hasFrameData(byte[] data, int length) {
        return findRange(data, length, true) != null;
    }

    static byte[] extractSequenceHeader(byte[] data, int length) {
        int[] range = sequenceRange(data, length);
        return range == null ? null : java.util.Arrays.copyOfRange(data, range[0], range[1]);
    }

    private static int[] sequenceRange(byte[] data, int length) {
        return findRange(data, length, false);
    }

    private static int[] findRange(byte[] data, int length, boolean frameData) {
        if (data == null || length <= 0 || length > data.length) return null;
        int pos = 0;
        int[] found = null;
        while (pos < length) {
            int start = pos;
            int header = data[pos++] & 0xff;
            // forbidden bit, reserved bit and mandatory low-overhead size field.
            if ((header & 0x81) != 0 || (header & 2) == 0) return null;
            int type = (header >> 3) & 15;
            if ((header & 4) != 0) {
                if (pos >= length || (data[pos++] & 7) != 0) return null;
            }
            long size = 0;
            boolean complete = false;
            for (int i = 0; i < 8 && pos < length; i++) {
                int value = data[pos++] & 0xff;
                size |= (long) (value & 127) << (7 * i);
                if ((value & 128) == 0) {
                    complete = true;
                    break;
                }
            }
            if (!complete || size > length - pos) return null;
            if ((frameData ? (type == 3 || type == 6) : type == 1) && size > 0) {
                found = new int[]{start, pos + (int) size};
            }
            pos += (int) size;
        }
        return found;
    }
}
