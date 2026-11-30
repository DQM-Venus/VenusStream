package com.venus.stream.media;

import java.text.Collator;
import java.util.Comparator;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 中文自然排序比较器工厂：按「数字段按数值、非数字段按中文拼音」的规则比较媒体标题。
 * 处于工具层，被 MediaIndex.inFolder 用于目录内条目与音频列表的排序，使「第2集」排在
 * 「第10集」之前、中文按拼音而非码位排列，贴近用户在资源管理器中的直觉。
 * 之所以拆成「数字段 / 非数字段」交替比较，是为了避免字典序把 10 排在 2 前面；
 * 数字比较前先剥离前导零、先比长度再比字典值，可在不转整数、不溢出的前提下处理任意长数字串。
 * 末尾以 id 兜底（由调用方 thenComparing 追加），保证同名条目顺序稳定，分页结果可复现。
 */
final class MediaNames {

    /** 把标题切成连续数字段或非数字段的正则：[0-9]+ 或 [^0-9]+，用于逐段比较。 */
    private static final Pattern NAME_PART = Pattern.compile("[0-9]+|[^0-9]+");
    /** 匹配数字段开头的前导零（保留最后一个 0），比较前剥离以忽略编号补零差异。 */
    private static final Pattern LEADING_ZEROES = Pattern.compile("^0+(?!$)");

    /** 工具类，禁止实例化。 */
    private MediaNames() {
    }

    /**
     * 创建中文自然排序比较器。
     * 用简体中文 Collator（SECONDARY 强度，区分重音但不区分大小写等主要差异）比较非数字段，
     * 数字段交由 compare 做数值化处理；返回的是无状态可复用的 Comparator。
     * @return 按数字数值 + 中文拼音排序的字符串比较器
     */
    static Comparator<String> order() {
        // 简体中文 Collator 让汉字按拼音排序，而非按 Unicode 码位。
        Collator collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        // SECONDARY：忽略大小写差异但保留重音等次要差异，适合文件名排序。
        collator.setStrength(Collator.SECONDARY);
        // 捕获 Collator，闭包委托给逐段比较实现。
        return (first, second) -> compare(first, second, collator);
    }

    /**
     * 逐段比较两个标题：同步推进两侧的「数字/非数字」分段，直到分出大小或一方用尽。
     * 两侧都是数字段时剥离前导零后先比长度、再比字典值（等价于按数值比较且不会整数溢出）；
     * 否则用中文 Collator 比较；某侧先无分段则更短者排前。
     * @param first 第一个标题
     * @param second 第二个标题
     * @param collator 中文比较器
     * @return 负/零/正 表示 first 小于/等于/大于 second
     */
    private static int compare(String first, String second, Collator collator) {
        // 用同一正则把两侧标题各自切成数字段与非数字段序列。
        var left = NAME_PART.matcher(first);
        var right = NAME_PART.matcher(second);
        // 以左侧分段为主循环，逐段与右侧对应分段比较。
        while (left.find()) {
        // 右侧已无分段而左侧还有，说明左侧更长、排在后面。
            if (!right.find()) return 1;
            String a = left.group();
            String b = right.group();
            int result;
        // 两侧当前分段同为数字段，走数值比较分支；否则走中文文本比较。
            if (a.charAt(0) >= '0' && a.charAt(0) <= '9' && b.charAt(0) >= '0' && b.charAt(0) <= '9') {
        // 剥离前导零：使 02 与 2 视为同一数值，避免补零影响顺序。
                a = LEADING_ZEROES.matcher(a).replaceFirst("");
                b = LEADING_ZEROES.matcher(b).replaceFirst("");
        // 去零后位数多者数值更大；位数相同再按字典序比较（等价于数值且无溢出风险）。
                result = Integer.compare(a.length(), b.length());
                if (result == 0) result = a.compareTo(b);
            } else {
        // 非数字段用中文 Collator 按拼音/权重比较。
                result = collator.compare(a, b);
            }
        // 当前分段已分出大小即返回，不再比较后续分段。
            if (result != 0) return result;
        }
        // 左侧用尽：右侧还有分段则左侧更短排前，否则两侧完全相等。
        return right.find() ? -1 : 0;
    }
}
