package com.venus.stream.media;

import java.text.Collator;
import java.util.Comparator;
import java.util.Locale;
import java.util.regex.Pattern;

final class MediaNames {

    private static final Pattern NAME_PART = Pattern.compile("[0-9]+|[^0-9]+");
    private static final Pattern LEADING_ZEROES = Pattern.compile("^0+(?!$)");

    private MediaNames() {
    }

    static Comparator<String> order() {
        Collator collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        collator.setStrength(Collator.SECONDARY);
        return (first, second) -> compare(first, second, collator);
    }

    private static int compare(String first, String second, Collator collator) {
        var left = NAME_PART.matcher(first);
        var right = NAME_PART.matcher(second);
        while (left.find()) {
            if (!right.find()) return 1;
            String a = left.group();
            String b = right.group();
            int result;
            if (a.charAt(0) >= '0' && a.charAt(0) <= '9' && b.charAt(0) >= '0' && b.charAt(0) <= '9') {
                a = LEADING_ZEROES.matcher(a).replaceFirst("");
                b = LEADING_ZEROES.matcher(b).replaceFirst("");
                result = Integer.compare(a.length(), b.length());
                if (result == 0) result = a.compareTo(b);
            } else {
                result = collator.compare(a, b);
            }
            if (result != 0) return result;
        }
        return right.find() ? -1 : 0;
    }
}
