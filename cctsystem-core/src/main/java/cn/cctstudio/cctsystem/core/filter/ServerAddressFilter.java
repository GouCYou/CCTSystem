package cn.cctstudio.cctsystem.core.filter;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Matches literal IPs and hostnames without resolving player-supplied names. */
final class ServerAddressFilter {
    private static final String DOT = "\\s{0,4}(?:\\.|\\[\\.\\]|\\(\\.\\)|点)\\s{0,4}";
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|[01]?[0-9]?[0-9])";
    private static final String PORT = "(?:\\s{0,3}:\\s{0,3}[0-9]{1,5}(?![0-9]))";
    private static final Pattern IP = Pattern.compile("(?<![0-9.])" + OCTET + "(?:" + DOT + OCTET + "){3}(?![0-9]|\\.[0-9])" + PORT + "?");
    private static final Pattern V6 = Pattern.compile("(?<![0-9a-f:])(?:\\[([a-f0-9:]{2,45})\\]" + PORT + "?|([a-f0-9:]{2,45}))(?![0-9a-f:])");
    private static final String LABEL = "[a-z0-9_][a-z0-9_-]{0,62}+";
    private static final Pattern HOST = Pattern.compile("(?<![a-z0-9_-])(?:(?:https?|minecraft)://)?("
        + LABEL + "(?:" + DOT + LABEL + "){0,12}" + DOT
        + "(?:[a-z]{2,63}(?=" + PORT + ")|[a-z]{2}|com|net|org|xyz|top|club|online|site|fun|vip|cc|icu|games?|play|mc|cloud|pro|live|server|world|shop|tech|wiki|space|link|app|dev|info|biz|network|studio|host|team|work|store|pw|lol|life|one|plus|services|asia|ltd|run|cafe|name|today|rocks|zone|craft|mine|city|bar|moe|win|art|chat|cool|love|game|click|ink|land|website|monster|group|fans|fit|help|best|xin|wang|网址|中国|网络|公司))"
        + "(?![a-z0-9_-])" + PORT + "?");
    private static final Pattern COLOR = Pattern.compile("(?i)[&§](?:#[0-9a-f]{6}|[0-9a-fk-orx])");
    private static final Pattern SEPARATOR = Pattern.compile(DOT);
    private ServerAddressFilter() {}

    static boolean mask(String input, List<String> allowed, boolean[] mask) {
        StringBuilder compact = new StringBuilder(input.length());
        int[] offsets = new int[input.length()];
        var colors = COLOR.matcher(input);
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if ((ch == '&' || ch == '§') && colors.region(i,input.length()).lookingAt()) {
                i = colors.end() - 1;
                continue;
            }
            if (Character.getType(ch) == Character.FORMAT || ch == '\u00ad') continue;
            if (ch >= '！' && ch <= '～') ch -= 0xfee0;
            if (ch == '。' || ch == '｡' || ch == '﹒') ch = '.';
            if (Character.isSpaceChar(ch)) ch = ' ';
            offsets[compact.length()] = i;
            compact.append(Character.toLowerCase(ch));
        }
        boolean found = false;
        for (Pattern pattern : List.of(IP, V6, HOST)) {
            if (pattern == V6 && compact.indexOf(":") < 0) continue;
            if (pattern != V6 && compact.indexOf(".") < 0 && compact.indexOf("点") < 0) continue;
            var match = pattern.matcher(compact);
            while (match.find()) {
                String host;
                if (pattern == V6) {
                    host = match.group(1) == null ? match.group(2) : match.group(1);
                    if (host.indexOf(':') == host.lastIndexOf(':') || host.equals("::")) continue;
                    // A colon and the restricted hex alphabet guarantee numeric-only parsing.
                    try { java.net.InetAddress.getByName(host); }
                    catch (java.net.UnknownHostException invalid) { continue; }
                } else {
                    host = SEPARATOR.matcher(pattern == HOST ? match.group(1) : match.group().split(":",2)[0].strip()).replaceAll(".");
                }
                String candidate = host;
                if (allowed.stream().map(s -> s.toLowerCase(Locale.ROOT)).anyMatch(s ->
                    candidate.equals(s) || pattern == HOST && candidate.endsWith("." + s))) continue;
                Arrays.fill(mask, offsets[match.start()], offsets[match.end()-1]+1, true);
                found = true;
            }
        }
        return found;
    }
}
