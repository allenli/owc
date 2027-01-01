package com.openweb.owc.waf;

import java.util.List;
import java.util.regex.Pattern;

/**
 * OWC 自研 SQL 注入启发式（{@code @owcSqli} 算子；不依赖 libinjection 或任何外部实现）。
 *
 * <p>思路：SQL 词法/结构特征的多模式检测（结构化 SELECT、UNION、DDL/DML、时间盲注、元数据、
 * 文件读写/命令执行函数、引号+布尔恒真/注释绕过、堆叠语句、错误回显函数等）。保守取向：
 * 只匹配明确的 SQL 结构，不把普通英文 "select" 单词当攻击；OWC 正/负语料校准，**不承诺与 libinjection 等价**。</p>
 */
public final class OwcSqli {

    private OwcSqli() {
    }

    private static final List<Pattern> PATTERNS = List.of(
            // UNION [ALL] SELECT
            Pattern.compile("(?is)\\bunion\\b[\\s/*+]+(?:all\\b[\\s/*+]+)?select\\b"),
            // SELECT * / SELECT a,b FROM ...
            Pattern.compile("(?is)\\bselect\\s+(?:distinct\\s+)?(?:\\*|[\\w`\"\\[\\].]+\\s*,\\s*[\\w`\"\\[\\].]+)\\s+from\\b"),
            // SELECT ... FROM ... WHERE/ORDER/LIMIT/GROUP/UNION
            Pattern.compile("(?is)\\bselect\\b[\\s\\S]{1,120}?\\bfrom\\b[\\s\\S]{1,120}?\\b(?:where|order\\s+by|limit|group\\s+by|having|union)\\b"),
            // DML/DDL
            Pattern.compile("(?is)\\b(?:insert\\s+into|update\\s+[\\w`\"\\[\\].]+\\s+set|delete\\s+from|drop\\s+(?:table|database)|truncate\\s+table|alter\\s+table|create\\s+(?:table|database))\\b"),
            // time-based
            Pattern.compile("(?is)\\b(?:sleep|benchmark|pg_sleep|waitfor\\s+delay)\\s*\\(?\\s*\\d"),
            // metadata / version
            Pattern.compile("(?is)\\b(?:information_schema|mysql\\.user|sqlite_master|pg_catalog|@@version|@@datadir|@@basedir)\\b"),
            Pattern.compile("(?is)\\b(?:version|database|user|current_user|system_user)\\s*\\(\\s*\\)"),
            // file / command / error-based
            Pattern.compile("(?is)\\b(?:load_file|into\\s+outfile|into\\s+dumpfile|xp_cmdshell|sp_executesql|extractvalue|updatexml)\\b"),
            Pattern.compile("(?is)\\b(?:floor|exp|rand)\\s*\\(\\s*(?:rand\\s*\\(|~|\\d)"),
            // quote + boolean tautology: ' or '1'='1 / " or 1=1
            Pattern.compile("(?is)['\"]\\s*(?:or|and)\\s+['\"]?\\s*[\\w\\d]+\\s*['\"]?\\s*=\\s*['\"]?\\s*[\\w\\d]+"),
            Pattern.compile("(?is)(?:^|[\\s(;'\"])or\\s+\\d+\\s*=\\s*\\d+\\b"),
            // quote followed by comment (bypass)
                        Pattern.compile("(?is)['\"]\\s*(?:--\\s|--$|#|/\\*\\s*!)"),
            // stacked statements
            Pattern.compile("(?is);\\s*(?:select|insert|update|delete|drop|alter|truncate|exec|execute)\\b"),
            // char()/concat() based evasion
            Pattern.compile("(?is)\\bchar\\s*\\(\\s*\\d+\\s*\\)"),
            Pattern.compile("(?is)\\bconcat\\s*\\([^)]{0,80}['\"]"),
            // information via ORDER BY N / HAVING 1=1
            Pattern.compile("(?is)\\b(?:order\\s+by|group\\s+by)\\s+\\d+\\s*(?:--|#|$)")
    );

    /** 是否疑似 SQL 注入（true → 命中）。 */
    public static boolean detect(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        if (v.length() < 4) {
            return false;
        }
        for (Pattern p : PATTERNS) {
            if (p.matcher(v).find()) {
                return true;
            }
        }
        return false;
    }
}
