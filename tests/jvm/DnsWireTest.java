package com.gushu.longvc;

import java.util.Arrays;

public final class DnsWireTest {
    private static byte[] address(int first, int second) {
        return new byte[] {(byte) 0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4,
                (byte) first, (byte) second, 0, 2};
    }

    private static byte[] response(byte[] query, byte[]... records) {
        byte[] answer = Arrays.copyOf(query, query.length + 16 * records.length);
        answer[2] = (byte) 0x81;
        answer[3] = (byte) 0x80;
        answer[7] = (byte) records.length;
        int position = query.length;
        for (byte[] record : records) {
            System.arraycopy(record, 0, answer, position, record.length);
            position += record.length;
        }
        return answer;
    }

    private static void expect(int flags, byte[] query, byte[] response, int length) {
        if (DnsWire.answerFlags(query, response, length) != flags) {
            throw new AssertionError("Unexpected answer classification for packet length " + length);
        }
    }

    public static void main(String[] args) {
        byte[] query = DnsWire.addressQuery("example.com");
        if (query.length != 29) throw new AssertionError("Invalid DNS question length");
        byte[] real = response(query, address(192, 0));
        expect(DnsWire.ADDRESS, query, real, real.length);
        byte[] fake = response(query, address(198, 19));
        expect(DnsWire.FAKE_ADDRESS, query, fake, fake.length);
        byte[] mixed = response(query, address(192, 0), address(198, 18));
        expect(DnsWire.ADDRESS | DnsWire.FAKE_ADDRESS, query, mixed, mixed.length);
        expect(0, query, mixed, mixed.length - 1);
        expect(0, query, real, query.length);
        byte[] truncated = real.clone();
        truncated[2] |= 2;
        expect(0, query, truncated, truncated.length);
        byte[] wrongId = real.clone();
        wrongId[0] ^= 1;
        expect(0, query, wrongId, wrongId.length);
        byte[] wrongQuestion = real.clone();
        wrongQuestion[13] = 'x';
        expect(0, query, wrongQuestion, wrongQuestion.length);
        byte[] wrongPointer = real.clone();
        wrongPointer[query.length + 1] = (byte) query.length;
        expect(0, query, wrongPointer, wrongPointer.length);
        byte[] failed = real.clone();
        failed[3] |= 2;
        expect(0, query, failed, failed.length);
        System.out.println("DNS wire validation passed");
    }
}
