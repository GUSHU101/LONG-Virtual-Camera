package com.gushu.longvc;

import java.io.UnsupportedEncodingException;
import java.net.IDN;
import java.net.URI;
import java.net.URLDecoder;
import java.util.Locale;

record ProxyEndpoint(String scheme, String host, int port, String user, String password) {
    static ProxyEndpoint parse(String input) {
        String value = input.trim();
        if (value.length() > 2048 || hasControls(value)) throw invalid();
        if (value.contains("://")) return parseUri(value);

        int separator = value.startsWith("[") ? value.indexOf(":", value.indexOf(']') + 1) : value.indexOf(':');
        if (separator < 0 || isHost(value)) return null;
        String host = hostName(value.substring(0, separator));
        String[] fields = value.substring(separator + 1).split(":", 3);
        if (fields.length == 2 || (fields.length == 3 && fields[1].isEmpty())) throw invalid();
        int port = portNumber(fields[0]);
        return new ProxyEndpoint("", host, port, fields.length == 3 ? fields[1] : "", fields.length == 3 ? fields[2] : "");
    }

    private static ProxyEndpoint parseUri(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            // URI parse errors can include the input and its credentials.
            throw invalid();
        }
        if (uri.getScheme() == null) throw invalid();
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int defaultPort = switch (scheme) {
            case "socks5", "socks5h" -> 1080;
            case "http" -> 80;
            case "https" -> 443;
            default -> throw invalid();
        };
        if (uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (!"".equals(uri.getRawPath()) && !"/".equals(uri.getRawPath()))) throw invalid();
        int port = uri.getPort() == -1 ? defaultPort : portNumber(Integer.toString(uri.getPort()));
        String host = hostName(uri.getHost());
        String rawAuth = uri.getRawUserInfo();
        if (rawAuth == null) return new ProxyEndpoint(scheme, host, port, "", "");
        int colon = rawAuth.indexOf(':');
        String user = decode(colon < 0 ? rawAuth : rawAuth.substring(0, colon));
        String password = colon < 0 ? "" : decode(rawAuth.substring(colon + 1));
        if (user.isEmpty() || hasControls(user) || hasControls(password)) throw invalid();
        return new ProxyEndpoint(scheme, host, port, user, password);
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), "UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static boolean isHost(String value) {
        try {
            hostName(value);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static int portNumber(String input) {
        String port = input.trim();
        if (!port.matches("[0-9]{1,5}")) throw invalid();
        int parsed = Integer.parseInt(port);
        if (parsed < 1 || parsed > 65535) throw invalid();
        return parsed;
    }

    static String hostName(String input) {
        String host = input.trim();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.indexOf(':') >= 0) {
            if (!host.matches("[a-fA-F0-9:.]+")) throw invalid();
            try {
                if (URI.create("http://[" + host + "]").getHost() != null) return host;
            } catch (IllegalArgumentException malformedIpv6) {
                throw invalid();
            }
            throw invalid();
        }
        String ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (ascii.isEmpty() || ascii.length() > 253 || !ascii.matches("[a-z0-9.-]+")) throw invalid();
        return ascii;
    }

    static boolean hasControls(String value) {
        return value.chars().anyMatch(ch -> ch <= 31 || ch == 127);
    }

    static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String octet : host.split("\\.")) {
            if (Integer.parseInt(octet) > 255) return false;
        }
        return true;
    }

    static boolean canUseAutomaticDoh(String host) {
        if (isIpLiteral(host)) return false;
        String domain = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        int dot = domain.lastIndexOf('.');
        if (dot < 0 || domain.equals("home.arpa") || domain.endsWith(".home.arpa")) return false;
        return switch (domain.substring(dot + 1)) {
            case "local", "localhost", "lan", "internal", "test", "invalid", "example", "onion" -> false;
            default -> true;
        };
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("proxy endpoint"); }

    @Override public String toString() { return "ProxyEndpoint"; }
}
