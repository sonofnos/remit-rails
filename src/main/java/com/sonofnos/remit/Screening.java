package com.sonofnos.remit;

import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * A small stand-in for sanctions screening. It ignores case, punctuation and word order and
 * allows one typo per word. The names are invented. Real screening needs real lists and far better matching.
 */
@Component
class Screening {
    private static final List<String> LIST = List.of("Ivan Blockedov", "Maria Testsanction", "Acme Shell Trading");

    boolean matches(String name) {
        var words = words(name);
        return LIST.stream().map(Screening::words).anyMatch(listed ->
                listed.stream().allMatch(l -> words.stream().anyMatch(w -> close(l, w))));
    }

    private static List<String> words(String name) {
        return Arrays.stream(name.toUpperCase().split("[^\\p{L}\\p{N}]+")).filter(w -> !w.isEmpty()).toList();
    }

    /** Equal, or one insertion, deletion or substitution apart. */
    private static boolean close(String a, String b) {
        if (Math.abs(a.length() - b.length()) > 1) return false;
        int i = 0;
        while (i < a.length() && i < b.length() && a.charAt(i) == b.charAt(i)) i++;
        int skipA = a.length() >= b.length() ? 1 : 0;
        int skipB = b.length() >= a.length() ? 1 : 0;
        return a.equals(b) || a.substring(i + skipA).equals(b.substring(i + skipB));
    }
}
