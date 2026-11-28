package org.zapretcap.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;

/** Перебор новых правил ciadpi. Шаблон сохраняет действующие списки доменов и UDP-группы. */
final class VpnStrategySearch implements Iterator<String> {
    private static final String[] SINGLE = {
            "-s 1+s", "-s 1+h", "-d 1+s", "-o 1+s", "-r 1+s",
            "-r 1+s -s 1", "-s 1 -s 1+s", "-s 1 -d 1+s", "-r 1+h -s 1+s"
    };
    private static final int[] POSITIONS = {1, 2, 4, 8, 16, 24, 32, 48, 64, 96, 128, 192};
    private static final String[] METHODS = {"-s", "-d", "-o", "-q", "-r"};
    private static final int[] TTLS = {3, 4, 5, 6, 7, 8, 10, 12};

    private final List<String> template;
    private final int manualTtl;
    private final List<Step> steps = new ArrayList<>();
    private int seed;
    private boolean fakeOnly = true;
    private int diagonal;
    private int depth = 1;
    private int[] indices;
    private String next;

    private static final class Step {
        final int position;
        final String args;
        final boolean fake;

        Step(int position, String args, boolean fake) {
            this.position = position;
            this.args = args;
            this.fake = fake;
        }
    }

    VpnStrategySearch(List<String> template, int manualTtl) {
        this.template = template;
        this.manualTtl = manualTtl;
        for (String method : METHODS) {
            for (int position : POSITIONS) {
                steps.add(new Step(position, method + " " + position, false));
            }
        }
        for (int position : POSITIONS) {
            if (manualTtl > 0) {
                addFake(position, manualTtl);
            } else {
                for (int ttl : TTLS) {
                    addFake(position, ttl);
                }
            }
        }
    }

    private void addFake(int position, int ttl) {
        steps.add(new Step(position, "-f " + position + " -t " + ttl + " --fake-hold 350", true));
    }

    @Override
    public boolean hasNext() {
        if (next == null) {
            next = advance();
        }
        return next != null;
    }

    @Override
    public String next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        String candidate = next;
        next = null;
        return candidate;
    }

    private String advance() {
        if (seed < SINGLE.length) {
            return render(SINGLE[seed++]);
        }
        if (fakeOnly) {
            int count = manualTtl > 0 ? 1 : TTLS.length;
            if (seed - SINGLE.length < count) {
                int ttl = manualTtl > 0 ? manualTtl : TTLS[seed - SINGLE.length];
                seed++;
                return render("-f -1 -t " + ttl + " --fake-hold 350");
            }
            fakeOnly = false;
        }
        // Число вариантов и длина растут вместе. Более длинные цепочки идут в тесты,
        // пока ещё остаются непроверенные значения для коротких.
        while (diagonal <= steps.size() + POSITIONS.length - 2) {
            int last = diagonal - depth + 1;
            if (depth > POSITIONS.length || last < depth - 1) {
                diagonal++;
                depth = 1;
                indices = null;
                continue;
            }
            if (last >= steps.size()) {
                depth++;
                continue;
            }
            if (indices == null) {
                indices = new int[depth];
                for (int i = 0; i < depth - 1; i++) {
                    indices[i] = i;
                }
                indices[depth - 1] = last;
            }
            String args = chain();
            if (!increment(last)) {
                indices = null;
                depth++;
            }
            if (args != null) {
                return render(args);
            }
        }
        return null;
    }

    private boolean increment(int last) {
        for (int i = indices.length - 2; i >= 0; i--) {
            int bound = last - (indices.length - 1 - i);
            if (indices[i] < bound) {
                indices[i]++;
                for (int j = i + 1; j < indices.length - 1; j++) {
                    indices[j] = indices[j - 1] + 1;
                }
                return true;
            }
        }
        return false;
    }

    private String chain() {
        Step[] ordered = new Step[indices.length];
        Set<Integer> positions = new HashSet<>();
        boolean fake = false;
        for (int i = 0; i < indices.length; i++) {
            Step step = steps.get(indices[i]);
            if (!positions.add(step.position) || (fake && step.fake)) {
                return null;
            }
            fake |= step.fake;
            ordered[i] = step;
        }
        Arrays.sort(ordered, (a, b) -> Integer.compare(a.position, b.position));
        StringBuilder args = new StringBuilder();
        for (Step step : ordered) {
            if (args.length() > 0) {
                args.append(' ');
            }
            args.append(step.args);
        }
        return args.toString();
    }

    static VpnStrategySearch actions(int manualTtl) {
        return new VpnStrategySearch(null, manualTtl);
    }

    private String render(String args) {
        if (template == null) {
            return args;
        }
        StringBuilder profile = new StringBuilder();
        for (String rule : template) {
            if (rule.startsWith("-K t,h -H %LISTS%/vpn-list-google.txt ")
                    || rule.startsWith("-K t,h -H %LISTS%/vpn-list-general.txt ")) {
                profile.append(rule, 0, rule.indexOf(".txt") + 4).append(' ').append(args);
            } else {
                profile.append(rule);
            }
            profile.append('\n');
        }
        return profile.toString();
    }
}
