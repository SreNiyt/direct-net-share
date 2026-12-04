package shinil.direct_share;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;

/** All root work goes through one su session per call. */
final class RootNat {

    private RootNat() {}

    static String run(String script) throws Exception {
        Process p = new ProcessBuilder("su").redirectErrorStream(true).start();
        DataOutputStream os = new DataOutputStream(p.getOutputStream());
        os.write((script + "\nexit\n").getBytes("UTF-8"));
        os.flush();
        os.close();

        StringBuilder out = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
        String line;
        while ((line = r.readLine()) != null) {
            out.append(line).append('\n');
        }
        r.close();
        p.waitFor();
        return out.toString();
    }

    /** Returns the current ip_forward value ("0" or "1"), or null if unreadable. */
    static String readForward() throws Exception {
        String v = run("cat /proc/sys/net/ipv4/ip_forward").trim();
        return v.matches("[01]") ? v : null;
    }

    static boolean enable(String subnet) throws Exception {
        String out = run(enableScript(subnet));
        return !out.contains("FAIL:");
    }

    static void disable(String subnet, String prevForward) throws Exception {
        run(disableScript(subnet, prevForward));
    }

    private static String enableScript(String s) {
        return "echo 1 > /proc/sys/net/ipv4/ip_forward || echo FAIL:forward\n"
                + removeRules(s)
                // forwarding: outbound first, then replies
                + "iptables -I FORWARD 1 -s " + s + " -j ACCEPT || echo FAIL:fwd-out\n"
                + "iptables -I FORWARD 2 -d " + s
                + " -m state --state RELATED,ESTABLISHED -j ACCEPT || echo FAIL:fwd-in\n"
                // NAT for traffic leaving through the upstream connection
                + "iptables -t nat -A POSTROUTING -s " + s + " -j MASQUERADE || echo FAIL:nat\n"
                // DNS: send client queries to 8.8.8.8 (UDP for normal lookups, TCP for large replies)
                + "iptables -t nat -A PREROUTING -s " + s
                + " -p udp --dport 53 -j DNAT --to-destination 8.8.8.8:53 || echo FAIL:dns\n"
                + "iptables -t nat -A PREROUTING -s " + s
                + " -p tcp --dport 53 -j DNAT --to-destination 8.8.8.8:53 2>/dev/null\n"
                // MSS clamp in both directions, so downloads and uploads both fit the upstream MTU
                + "iptables -t mangle -I FORWARD 1 -s " + s
                + " -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null\n"
                + "iptables -t mangle -I FORWARD 1 -d " + s
                + " -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null\n";
    }

    private static String disableScript(String s, String prevForward) {
        String restore = prevForward != null
                ? "echo " + prevForward + " > /proc/sys/net/ipv4/ip_forward 2>/dev/null\n"
                : "";
        return removeRules(s) + restore;
    }

    /** Removes every copy of each rule we add. Looping means crashes never leave duplicates. */
    private static String removeRules(String s) {
        return loopDelete("nat POSTROUTING -s " + s + " -j MASQUERADE")
                + loopDelete("filter FORWARD -s " + s + " -j ACCEPT")
                + loopDelete("filter FORWARD -d " + s + " -m state --state RELATED,ESTABLISHED -j ACCEPT")
                + loopDelete("nat PREROUTING -s " + s + " -p udp --dport 53 -j DNAT --to-destination 8.8.8.8:53")
                + loopDelete("nat PREROUTING -s " + s + " -p tcp --dport 53 -j DNAT --to-destination 8.8.8.8:53")
                + loopDelete("mangle FORWARD -s " + s + " -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu")
                + loopDelete("mangle FORWARD -d " + s + " -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu");
    }

    /** spec is "table chain match...". Deletes until iptables finds no matching rule. */
    private static String loopDelete(String spec) {
        String[] p = spec.split(" ", 3);
        return "while iptables -t " + p[0] + " -D " + p[1] + " " + p[2] + " 2>/dev/null; do :; done\n";
    }
}
