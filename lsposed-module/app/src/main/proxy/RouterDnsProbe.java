package com.gushu.longvc;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.FutureTask;

public final class RouterDnsProbe {
    // A cold upstream tunnel may need to authenticate and establish HTTPS
    // before the DNS answer is available. A valid response returns immediately.
    private static final int READ_TIMEOUT = 8000;
    private static final int MAX_REPLY = 4096;
    private static final InetSocketAddress LISTENER = new InetSocketAddress("127.0.0.1", 15353);

    public static void main(String[] args) throws Exception {
        FutureTask<Boolean> udp = new FutureTask<>(RouterDnsProbe::udp);
        FutureTask<Boolean> tcp = new FutureTask<>(RouterDnsProbe::tcp);
        new Thread(udp, "router-dns-udp").start();
        new Thread(tcp, "router-dns-tcp").start();
        int failure = (udp.get() ? 0 : 1) | (tcp.get() ? 0 : 2);
        System.exit(failure == 0 ? 0 : 20 + failure);
    }

    private static boolean udp() {
        byte[] query = DnsWire.addressQuery("example.com");
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(LISTENER);
            socket.setSoTimeout(READ_TIMEOUT);
            socket.send(new DatagramPacket(query, query.length));
            byte[] buffer = new byte[MAX_REPLY];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            socket.receive(packet);
            return DnsWire.answerFlags(query, buffer, packet.getLength()) == DnsWire.ADDRESS;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static boolean tcp() {
        byte[] query = DnsWire.addressQuery("example.com");
        try (Socket socket = new Socket()) {
            socket.connect(LISTENER, 1000);
            socket.setSoTimeout(READ_TIMEOUT);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(query.length);
            out.write(query);
            out.flush();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int size = in.readUnsignedShort();
            if (size < query.length || size > MAX_REPLY) return false;
            byte[] reply = new byte[size];
            in.readFully(reply);
            return DnsWire.answerFlags(query, reply, size) == DnsWire.ADDRESS;
        } catch (IOException unavailable) {
            return false;
        }
    }
}
