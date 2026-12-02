package com.gushu.longvc;

import java.util.concurrent.ThreadLocalRandom;

final class DnsWire {
    static final int ADDRESS = 1;
    static final int FAKE_ADDRESS = 2;
    private static final int HEADER = 12;

    static byte[] addressQuery(String name) {
        byte[] query = new byte[HEADER + name.length() + 2 + 4];
        int id = ThreadLocalRandom.current().nextInt(65536);
        query[0] = (byte) (id >> 8);
        query[1] = (byte) id;
        query[2] = 1;
        query[5] = 1;
        int offset = HEADER;
        for (String label : name.split("\\.")) {
            query[offset++] = (byte) label.length();
            for (int i = 0; i < label.length(); i++) query[offset++] = (byte) label.charAt(i);
        }
        query[query.length - 3] = 1; // Type A
        query[query.length - 1] = 1; // Class IN
        return query;
    }

    static int answerFlags(byte[] query, byte[] response, int length) {
        if (length < query.length || length > response.length
                || response[0] != query[0] || response[1] != query[1]
                || (response[2] & 0xfa) != 0x80 || (response[3] & 15) != 0
                || read16(response, 4) != 1) return 0;
        for (int i = HEADER; i < query.length; i++) {
            if (response[i] != query[i]) return 0;
        }
        int flags = 0;
        int offset = query.length;
        int count = read16(response, 6);
        for (int i = 0; i < count; i++) {
            int header = skipName(response, offset, length);
            if (header < 0 || header + 10 > length) return 0;
            int type = read16(response, header);
            int family = read16(response, header + 2);
            int size = read16(response, header + 8);
            int data = header + 10;
            if (data + size > length) return 0;
            if (type == 1 && family == 1 && size == 4) {
                if (isFakeAddress(response, data)) flags |= FAKE_ADDRESS;
                else if (response[data] != 0) flags |= ADDRESS;
            }
            offset = data + size;
        }
        return flags;
    }

    private static int skipName(byte[] response, int offset, int length) {
        while (offset < length) {
            int label = response[offset++] & 255;
            if (label == 0) return offset;
            if ((label & 0xc0) == 0xc0) {
                if (offset >= length) return -1;
                int pointer = ((label & 0x3f) << 8) | (response[offset] & 255);
                return pointer >= HEADER && pointer < offset - 1 ? offset + 1 : -1;
            }
            if (label > 63 || offset + label >= length) return -1;
            offset += label;
        }
        return -1;
    }

    static boolean isFakeAddress(byte[] address, int offset) {
        return (address[offset] & 255) == 198 && (address[offset + 1] & 254) == 18;
    }

    private static int read16(byte[] bytes, int offset) {
        return ((bytes[offset] & 255) << 8) | (bytes[offset + 1] & 255);
    }
}
