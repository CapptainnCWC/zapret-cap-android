package org.zapretcap.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.stream.Stream;

public final class ProfileTransferTest {
    public static void main(String[] args) throws IOException {
        try (Stream<Path> profiles = Files.list(Path.of(args[0]))) {
            for (Path profile : (Iterable<Path>) profiles.filter(p -> p.toString().endsWith(".vpn"))::iterator) {
                ProfileTransfer.validateRules(Files.readAllLines(profile));
            }
        }
        ProfileTransfer.validateRules(Arrays.asList("# dc 2", "-K t,h -H :example.com -f -1 -t 6 --fake-hold 350",
                "# dc -2", "-K u -V 443 -a 3 -l %FAKE%/ACTIVE_DISCORD_UDP.bin"));
        for (String invalid : Arrays.asList("-H /data/local/tmp/list", "-l %FAKE%/../other.bin",
                "--pidfile /data/local/tmp/pid", "-s -i", "-p 4444", "-f")) {
            try {
                ProfileTransfer.validateRules(Collections.singletonList(invalid));
                throw new AssertionError("Accepted invalid rule: " + invalid);
            } catch (IOException expected) {
                // Invalid imports must not reach ciadpi.
            }
        }
        System.out.println("Существующие форматы профилей приняты. Посторонние пути и параметры отклонены.");
    }
}
