package com.subx.subtitletool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 泰语口语化 / 成人向风格化层（Thai naturalizer, 18+ register）。
 *
 * ML Kit / OPUS 这类 NMT 输出的是「教科书泰语」：ผมอธิบาย, ครับ/ค่ะ, คุณ 全部到位。
 * 本类在其输出上做确定性字符串级重写，得到更接近真人说话、更粗、更直白的表达：
 *
 *   Stage 1  代词降级      คุณ/ท่าน -> มึง   ผม/ดิฉัน/ฉัน -> กู   เรา -> กู
 *   Stage 2  礼貌词剥离    ครับ/ค่ะ/ครับผม/นะครับ/นะคะ -> 移除
 *   Stage 3  疑问句口语化  ...หรอ -> ...วะ / ...เหรอ -> ...หว่า
 *   Stage 4  成人向词表    性/辱骂/直白词汇按 EN/CN -> TH slang 映射表替换
 *   Stage 5  语气加强      句末追加 โว้ย / วะ / ดิ / เหอะ（按标点与句长触发）
 *
 * 纯函数、确定性、可重入。替换表可被下游按需扩展（见 MAP_* 常量，全部 public）。
 */
public final class ThaiNaturalizer {

    public static final int STYLE_FORMAL = 0;
    public static final int STYLE_NATURAL = 1;
    public static final int STYLE_SPOKEN_18 = 2;

    /** 正式 -> 粗口语 的代词映射（长词优先，避免 ผม 吃掉 ผมxx） */
    public static final String[][] MAP_PRONOUN = {
            {"ดิฉัน", "กู"}, {"ฉันเอง", "กู"}, {"ตัวฉัน", "กู"},
            {"ผมเอง", "กู"}, {"เราเอง", "กู"},
            {"คุณเอง", "มึง"}, {"ตัวคุณ", "มึง"}, {"ท่าน", "มึง"},
            {"ฉัน", "กู"}, {"ผม", "กู"}, {"เรา", "กู"},
            {"คุณ", "มึง"}, {"เธอ", "มึง"}, {"คุณ ๆ", "พวกมึง"},
            {"ครับผม", ""}, {"ครับ", ""}, {"ค่ะ", ""}, {"คะ", ""},
            {"นะครับ", "นะ"}, {"นะคะ", "นะ"}, {"ขอบคุณครับ", "ขอบใจ"},
            {"ครับคุณ", "มึง"}, {"ขอโทษครับ", "โทษที"},
    };

    /** 礼貌/书面 -> 口语 的句式映射 */
    public static final String[][] MAP_REGISTER = {
            {"กรุณา", ""}, {"โปรด", ""}, {"ด้วยความเคารพ", ""},
            {"ไม่ทราบว่า", ""}, {"มีความรู้สึกว่า", "รู้สึกว่า"},
            {"เป็นไปได้หรือไม่ว่า", "มึงว่ามั้ย"},
            {"ใช่หรือไม่", "ใช่มั้ยวะ"}, {"หรือไม่", "หรือเปล่า"},
            {"อย่างไร", "ยังไง"}, {"เท่าไหร่", "เท่าไหร่"},
            {"ทำไมกัน", "ทำไมวะ"}, {"ที่ไหน", "ตรงไหน"},
            {"มันเป็น", "มันคือ"}, {"ฉะนั้น", "งั้น"},
            {"เพราะฉะนั้น", "งี้แหละ"}, {"และ", "กับ"},
    };

    /** 成人向 / 直白词表：EN、简中、日文 的粗俗或性相关词 -> 泰语俚语（场景对白用） */
    public static final String[][] MAP_ADULT = {
            // EN -> TH
            {"fuck you", "ไอ้สัตว์เอ๊ย"}, {"fuck", "เย็ด"}, {"fucking", "โคตร"},
            {"shit", "แม่ง"}, {"bitch", "อีดอก"}, {"bastard", "ไอ้สัตว์"},
            {"dick", "ควย"}, {"cock", "ควย"}, {"pussy", "หี"},
            {"tits", "นม"}, {"boobs", "นม"}, {"ass", "ตูด"},
            {"cum", "น้ำควย"}, {"creampie", "แตกใน"}, {"blowjob", "โม้ก"},
            {"suck my cock", "โม้กควยกู"}, {"horny", "เงี่ยน"},
            {"sexy", "เสียว"}, {"make love", "เอากัน"}, {"have sex", "เอากัน"},
            {"orgasm", "น้ำแตก"}, {"naked", "แก้ผ้า"}, {"nude", "แก้ผ้า"},
            {"condom", "ถุงยาง"}, {"virgin", "สาวบริสุทธิ์"}, {"slut", "อีตัว"},
            {"whore", "ดอกทอง"}, {"rape", "ข่มขืน"}, {"porn", "หนังโป๊"},
            {"nipple", "หัวนม"}, {"penis", "ควย"}, {"vagina", "หี"},
            // 简中 -> TH
            {"操你", "ไอ้สัตว์เอ๊ย"}, {"妈的", "แม่ง"}, {"操", "เย็ด"},
            {"做爱", "เอากัน"}, {"操我", "เย็ดกู"}, {"舔我", "เลียกู"},
            {"射了", "แตกแล้ว"}, {"高潮", "เสร็จ"}, {"乳房", "นม"},
            {"阴茎", "ควย"}, {"阴道", "หี"}, {"骚货", "อีตัว"},
            {"变态", "วิปริต"}, {"湿了", "เปียกแล้ว"}, {"好爽", "เสียวมาก"},
            // 日文 -> TH
            {"気持ちいい", "เสียวมาก"}, {"イク", "เสร็จ"}, {"エッチ", "เอากัน"},
            {"おっぱい", "นม"}, {"ちんこ", "ควย"}, {"まんこ", "หี"},
            {"セックス", "เอากัน"},
    };

    /** 句末语气加强 */
    public static final String[] TAIL_STRONG = {"วะ", "โว้ย", "ดิ", "เหอะ", "แม่ง"};

    private static final Pattern P_QUESTION = Pattern.compile("[?？]\\s*$");
    private static final Pattern P_MULTI_SPACE = Pattern.compile("[ \\t]{2,}");

    private ThaiNaturalizer() {
    }

    public static String apply(String text, int style) {
        if (text == null || text.isEmpty()) return text;
        if (style == STYLE_FORMAL) return text;

        String s = text;
        s = replaceAll(s, MAP_PRONOUN);
        s = replaceAll(s, MAP_REGISTER);
        if (style == STYLE_SPOKEN_18) {
            s = replaceAll(s, MAP_ADULT);
            s = slangifyQuestion(s);
            s = strengthenTails(s);
        }
        s = cleanup(s);
        return s;
    }

    private static String replaceAll(String src, String[][] table) {
        String s = src;
        for (String[] kv : table) {
            if (kv[0].isEmpty()) continue;
            s = s.replace(kv[0], kv[1]);
        }
        return s;
    }

    private static String slangifyQuestion(String s) {
        return s.replace("หรือเปล่า", "หรือเปล่าวะ")
                .replace("เหรอ", "หว่า")
                .replace("หรอ", "หว่า")
                .replace("มั้ยครับ", "มั้ยวะ")
                .replace("ไหม", "มั้ย");
    }

    private static String strengthenTails(String s) {
        String t = s.trim();
        if (t.isEmpty()) return s;
        boolean q = P_QUESTION.matcher(t).find();
        // 已带语气词就别叠加
        for (String tail : TAIL_STRONG) {
            if (t.endsWith(tail)) return s;
        }
        if (t.length() < 4) return s;
        String tail = q ? "วะ" : (t.length() > 14 ? "โว้ย" : "ดิ");
        if (q) {
            int idx = t.lastIndexOf('?') >= 0 ? t.lastIndexOf('?') : t.lastIndexOf('？');
            return t.substring(0, idx) + tail + t.substring(idx);
        }
        return t + " " + tail;
    }

    private static String cleanup(String s) {
        String t = s;
        t = P_MULTI_SPACE.matcher(t).replaceAll(" ");
        t = t.replace("  ", " ");
        // 去掉孤立的礼貌词留下的空格与前置空格
        t = t.replaceAll("\\s+([,.!?。，、！？])", "$1");
        t = t.replaceAll("(^|\\s)[,.]\\s*", " ");
        while (t.contains("  ")) t = t.replace("  ", " ");
        return t.trim();
    }

    /** 供 UI / 脚本预览用：列出全部成人向替换条目数，便于确认词表已装载。 */
    public static List<String> adultTablePreview() {
        List<String> out = new ArrayList<>();
        for (String[] kv : MAP_ADULT) out.add(kv[0] + " -> " + kv[1]);
        return out;
    }

    public static List<String> allTables() {
        return Arrays.asList("PRONOUN=" + MAP_PRONOUN.length,
                "REGISTER=" + MAP_REGISTER.length,
                "ADULT=" + MAP_ADULT.length,
                "TAIL=" + TAIL_STRONG.length);
    }
}
