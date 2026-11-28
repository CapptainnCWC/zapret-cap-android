package org.zapretcap.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class TgRouteProfileTest {
    public static void main(String[] args) throws IOException {
        List<String> defaults = Collections.singletonList("-s 1");
        Map<Integer, List<String>> parts = new LinkedHashMap<>();
        parts.put(2, Collections.emptyList());
        parts.put(4, Arrays.asList("-s 1", "-d 2"));
        parts.put(-2, Collections.singletonList("-o 4"));
        parts.put(-4, Collections.singletonList("-s 8"));

        TgRouteProfile source = new TgRouteProfile(defaults, parts);
        TgRouteProfile saved = TgRouteProfile.readDraft(new BufferedReader(new StringReader(source.serialize())));
        if (!saved.rules.equals(parts) || !saved.forRoute(5).equals(defaults)
                || !saved.forRoute(2).isEmpty() || !saved.forRoute(-2).equals(parts.get(-2))) {
            throw new AssertionError("После чтения профиля изменились отдельные маршруты");
        }
        try {
            TgRouteProfile.readDraft(new BufferedReader(new StringReader(source.serialize() + "# dc 2\n")));
            throw new AssertionError("Файл с повторной секцией принят");
        } catch (IOException expected) {
            System.out.println("Маршруты TG WS Proxy сохранены отдельно");
        }
    }
}
