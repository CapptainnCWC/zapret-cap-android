package org.zapretcap.app;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class VpnProfilePartsTest {
    private static final List<String> BASE = Arrays.asList(
            "-j %LISTS%/vpn-ipset-exclude.txt",
            "-K u -V 443 -a 6",
            "-K u -V 19294-19344 -a 10 -l %FAKE%/ACTIVE_DISCORD_UDP.bin",
            "-K u -V 50000-50100 -a 11 -l %FAKE%/ACTIVE_DISCORD_UDP.bin",
            "-K t,h -H " + VpnProfileParts.EXCLUDE,
            "-K t -H " + VpnProfileParts.GOOGLE + " -s 3",
            "-K h -H " + VpnProfileParts.GOOGLE + " -s 6",
            "-K t,h -H " + VpnProfileParts.GENERAL + " -d 4",
            "-K t,h -j %IPSET% -s 9");

    public static void main(String[] args) {
        List<String> youtube = VpnProfileParts.tcp(BASE, Collections.singletonList("youtube.com"),
                Collections.singletonList("youtube.com"), Collections.singletonList("discord.com"));
        require(youtube.equals(Arrays.asList("-K t -H :youtube.com -s 3", "-K h -H :youtube.com -s 6")),
                "The source protocol and host scope must be preserved");
        List<String> discord = VpnProfileParts.tcp(BASE, Collections.singletonList("discord.com"),
                Collections.singletonList("youtube.com"), Collections.singletonList("discord.com"));
        require(discord.equals(Collections.singletonList("-K t,h -H :discord.com -d 4")), "Wrong Discord TCP rules");
        List<String> freeze = VpnProfileParts.freeze(BASE, Collections.singletonList("test.example"));
        require(freeze.equals(Collections.singletonList("-K t,h -H :test.example -s 9")), "DPI scope is too broad");
        List<String> udp = VpnProfileParts.udp443(Collections.singletonList("-K u -V 443 -a 24"));
        List<String> profile = VpnProfileParts.assemble(BASE, Arrays.asList(youtube, udp, discord, freeze));
        require(profile.contains("-K u -V 443 -a 24") && !profile.contains(BASE.get(1)), "UDP/443 was not replaced");
        require(profile.indexOf(BASE.get(2)) + 1 == profile.indexOf(BASE.get(3)), "Discord voice changed");
        require(profile.contains(BASE.get(0)) && profile.contains(BASE.get(4)), "Exclusions were dropped");
        require(profile.contains("-K t,h -H :discord.com -d 4"), "TCP groups from another profile were lost");
        require(!VpnProfileParts.under("badexample.com", "example.com"), "Suffix must respect DNS label boundaries");
        System.out.println("VpnProfilePartsTest passed");
    }

    private static void require(boolean predicate, String message) {
        if (!predicate) {
            throw new AssertionError(message);
        }
    }
}
