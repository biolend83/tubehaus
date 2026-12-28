//! Numbers and times in YouTube's texts, in the languages it writes them in.
use std::sync::LazyLock;
use std::time::{SystemTime, UNIX_EPOCH};

use regex::Regex;

/// What a number's own word multiplies it by. The longer ones first: "mil" starts with "m".
const TIMES: &[(&str, i128)] = &[
    ("lakh", 100000), ("crore", 10000000), ("mil", 1000), ("mio", 1000000), ("mln", 1000000),
    ("mrd", 1000000000), ("tys", 1000), ("тыс", 1000), ("тис", 1000), ("млн", 1000000), ("млрд", 1000000000),
    ("jt", 1000000), ("rb", 1000), ("bin", 1000), ("mn", 1000000), ("md", 1000000000), ("ألف", 1000),
    ("آلاف", 1000), ("مليون", 1000000), ("ملايين", 1000000), ("مليارات", 1000000000), ("مليار", 1000000000),
    ("k", 1000), ("m", 1000000), ("b", 1000000000), ("천", 1000), ("만", 10000), ("억", 100000000), ("千", 1000),
    ("万", 10000), ("萬", 10000), ("亿", 100000000), ("億", 100000000),
];

static NUMBER: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[0-9]+(?:[., \u{a0}][0-9]+)*").expect("a pattern"));
static NOTHING: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\bno\b|없음").expect("a pattern"));

/// Arabic-Indic digits, with their own decimal and thousands marks ("١٫٢ ألف").
fn western(c: char) -> char {
    match c {
        '٠'..='٩' => char::from(b'0' + (c as u32 - '٠' as u32) as u8),
        '٫' => '.',
        '٬' => ',',
        '\u{202f}' => ' ',
        c => c,
    }
}

/// "1.2M views", "조회수 79만회", "1,234 views", "12万回視聴" as a number. None when there is none in it.
pub fn count(text: &str) -> Option<i64> {
    let text: String = text.chars().map(western).collect::<String>().to_lowercase();
    if text.trim().is_empty() { return None; }
    let letter = |s: &str| s.starts_with(|c: char| c.is_ascii_alphabetic());
    for m in NUMBER.find_iter(&text) {
        let (n, rest) = (m.as_str(), &text[m.end()..]);
        let word = rest.trim_start();
        if let Some((_, by)) = TIMES.iter().find(|(w, _)| word.strip_prefix(w).is_some_and(|r| !letter(r))) {
            // one comma with a digit or two after it is a decimal one ("1,5 mil")
            let decimal = n.split_once(',').is_some_and(|(a, b)| b.len() <= 2 && (a.to_owned() + b).bytes().all(|b| b.is_ascii_digit()));
            let n: String = if decimal { n.replace(',', ".") } else { n.replace(',', "") }.split([' ', '\u{a0}']).collect();
            let (whole, part) = n.split_once('.').unwrap_or((&n, ""));
            // (whole numbers throughout: 1.15 times 100000 falls just below 115000 otherwise)
            let n: i128 = format!("{whole}{part}").parse().ok()?;
            return i64::try_from(n * by / 10i128.pow(u32::try_from(part.len()).ok().filter(|p| *p < 30)?)).ok();
        }
        if letter(rest) { continue; }                // "5min" counts nothing
        return n.chars().filter(char::is_ascii_digit).collect::<String>().parse().ok();
    }
    NOTHING.is_match(&text).then_some(0)
}

/// How each unit's word starts, and its seconds.
const UNITS: &[(&str, i64)] = &[
    (r"second|sec|초|秒|segundo|seconde|sekunde|секунд|detik|saniye|सेकंड|সেকেন্ড|giây|sekund|ثاني|ثوان", 1),
    (r"minute|min|분|分|minuto|минут|хв|menit|dakika|मिनट|মিনিট|phút|دقيق|دقائق", 60),
    (r"hour|시간|時間|小时|小時|hora|heure|stunde|час|годин|jam|saat|घंट|ঘণ্টা|giờ|godz|ساع|or[ae]$|h$", 3600),
    (r"day|일|日|天|día|dia|jour|tag|день|дня|дней|дні|дн|hari|gün|दिन|দিন|ngày|dzie|dni|giorn[oi]|يوم|أيام|ايام|gg?$", 86400),
    (r"week|주|週|周|semana|semaine|woche|недел|тиж|minggu|hafta|सप्ताह|हफ़्त|সপ্তাহ|tuần|tydz|tygod|settiman|أسبوع|أسابيع|اسبوع|اسابيع|sett$", 604800),
    (r"month|개월|달|か月|ヶ月|个月|個月|mes|mois|monat|месяц|міс|bulan|ay|माह|महीन|মাস|tháng|miesi|شهر|أشهر|اشهر", 2592000),
    (r"year|년|年|año|ano|an|jahr|год|лет|рік|рок|р\b|tahun|yıl|वर्ष|साल|বছর|năm|rok|lat|سن|عام|أعوام|اعوام", 31536000),
];

static AGO: LazyLock<Vec<(Regex, i64)>> = LazyLock::new(|| UNITS.iter().map(|(p, s)| (Regex::new(&format!("^(?:{p})")).expect("a pattern"), *s)).collect());
/// YouTube's short English ages: "13d ago", "2w ago". Only with the "ago": "1D" alone can be a channel's name.
static SHORT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)([0-9]+)\s*(d|w|mo|y)\s+ago\b").expect("a pattern"));
static WORD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"([0-9]+)\s*([^0-9\s,.]+)").expect("a pattern"));
/// Arabic writes one and two without a digit: "قبل ساعة واحدة" (an hour ago), "منذ يومين" (two days ago).
static ARABIC: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?:قبل|منذ)\s+(\S+)").expect("a pattern"));

pub fn now() -> i64 { SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64) }

/// "3 days ago", "3일 전", "Streamed 2 weeks ago": how many seconds that is. None when it can't be read.
pub fn age(text: &str) -> Option<i64> {
    let text: String = text.chars().map(western).collect();
    if let Some(m) = SHORT.captures(&text) {
        let unit = match m[2].to_lowercase().as_str() { "d" => 86_400, "w" => 7 * 86_400, "mo" => 30 * 86_400, _ => 365 * 86_400 };
        return m[1].parse::<i64>().ok()?.checked_mul(unit);
    }
    let (n, word) = if let Some(m) = WORD.captures(&text) {
        (m[1].parse::<i64>().ok()?, m[2].to_lowercase())
    } else {
        let word = ARABIC.captures(&text)?[1].to_owned();
        (if word.ends_with("ين") || word.ends_with("ان") { 2 } else { 1 }, word)
    };
    // Ukrainian "5 год тому" is hours; Russian "1 год назад" a year
    if word == "год" && text.contains("тому") { return n.checked_mul(3600); }
    AGO.iter().find(|(p, _)| p.is_match(&word)).and_then(|(_, s)| n.checked_mul(*s))
}

/// The second it means; 0 when it can't be read.
pub fn ago(text: &str) -> i64 { age(text).map_or(0, |s| now() - s) }

/// The second a date names, as YouTube writes them: "2026-12-01T03:00:05-08:00", "2026-12-01T11:00:05Z", "2026-12-01".
pub fn when(text: &str) -> Option<i64> {
    static DATE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^([0-9]{4})-([0-9]{2})-([0-9]{2})(?:[T ]([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:\.[0-9]+)?)?(?:Z|([+-])([0-9]{2}):?([0-9]{2}))?)?$").expect("a pattern"));
    let m = DATE.captures(text.trim())?;
    let n = |i: usize| m.get(i).and_then(|x| x.as_str().parse::<i64>().ok()).unwrap_or(0);
    let (year, month, day) = (n(1), n(2), n(3));
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) { return None; }
    // days since 1970, the year beginning in March so that a leap day is its last
    let year = if month <= 2 { year - 1 } else { year };
    let days = 365 * year + year / 4 - year / 100 + year / 400 + (153 * ((month + 9) % 12) + 2) / 5 + day - 1 - 719_468;
    let ahead = (n(8) * 60 + n(9)) * if m.get(7).is_some_and(|s| s.as_str() == "-") { -60 } else { 60 };
    Some(days * 86_400 + n(4) * 3600 + n(5) * 60 + n(6) - ahead)
}

/// The day of a second, as "2026-12-01" (UTC).
pub fn date(at: i64) -> String {
    let days = at.div_euclid(86_400) + 719_468;
    let era = days.div_euclid(146_097);
    let of_era = days.rem_euclid(146_097);
    let year = (of_era - of_era / 1460 + of_era / 36_524 - of_era / 146_096) / 365;
    let of_year = of_era - (365 * year + year / 4 - year / 100);
    let m = (5 * of_year + 2) / 153;                 // (from March)
    let month = if m < 10 { m + 3 } else { m - 9 };
    format!("{:04}-{month:02}-{:02}", year + era * 400 + i64::from(month <= 2), of_year - (153 * m + 2) / 5 + 1)
}

/// "1:02:03" in seconds; anything else is 0.
pub fn clock(text: &str) -> i64 {
    let parts: Vec<&str> = text.trim().split(':').collect();
    let good = (2..=3).contains(&parts.len()) && parts.iter().enumerate().all(|(i, p)| !p.is_empty() && p.len() <= if i == 0 { 9 } else { 2 } && p.bytes().all(|b| b.is_ascii_digit()));
    if good { parts.iter().fold(0, |n, p| n * 60 + p.parse::<i64>().unwrap_or(0)) } else { 0 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn counts_in_many_languages() {
        for (text, n) in [
            ("1.15 lakh views", 115000), ("1.001K views", 1001), ("1.2345K views", 1234),
            ("1.2M views", 1200000), ("조회수 79만회", 790000), ("1,234 views", 1234), ("12万回視聴", 120000),
            ("No views", 0), ("조회수 1.5억회", 150000000), ("1,5 mil visualizações", 1500),
            ("2.3 млн просмотров", 2300000), ("구독자 123만명", 1230000), ("13 тис. переглядів", 13000),
            ("1,7 млн переглядів", 1700000), ("12.616 visualizzazioni", 12616), ("7,5K visualizzazioni", 7500),
            ("1,1\u{a0}Mln di visualizzazioni", 1100000), ("25 مليون مشاهدة", 25000000),
            ("717 ألف مشترك", 717000), ("1.2 مليار مشاهدة", 1200000000), ("3 آلاف مشاهدة", 3000),
            ("١٫٢ ألف مشاهدة", 1200), ("٨٥٠ مشاهدة", 850), ("1,234 مشاهدة", 1234),
        ] {
            assert_eq!(count(text), Some(n), "{text}");
        }
        assert_eq!(count(""), None);
        assert_eq!(count("no numbers here at all".trim_start_matches("no ")), None);
    }

    #[test]
    fn ages_in_many_languages() {
        for (text, s) in [
            ("3 days ago", 259200), ("3일 전", 259200), ("Streamed 2 weeks ago", 1209600), ("5분 전", 300),
            ("1年前", 31536000), ("hace 2 horas", 7200), ("2 дні тому", 172800), ("17 год тому", 61200),
            ("1 год назад", 31536000), ("3 тижні тому", 1814400), ("1 міс. тому", 2592000),
            ("2 р. тому", 63072000), ("12 घंटे पहले", 43200), ("1 दिन पहले", 86400), ("4 सप्ताह पहले", 2419200),
            ("2 माह पहले", 5184000), ("10 वर्ष पहले", 315360000), ("46 मिनट पहले स्ट्रीम किया गया", 2760),
            ("9 ঘণ্টা আগে", 32400), ("1 দিন আগে", 86400), ("3 সপ্তাহ আগে", 1814400), ("2 মাস আগে", 5184000),
            ("17 বছর পূর্বে", 536112000), ("46 মিনিট আগে এ স্ট্রীম হয়েছে", 2760), ("18 giờ trước", 64800),
            ("Phát trực tiếp 4 ngày trước", 345600), ("2 tuần trước", 1209600), ("8 tháng trước", 20736000),
            ("12 năm trước", 378432000), ("Phát trực tiếp 46 phút trước", 2760), ("18 godzin temu", 64800),
            ("3 godziny temu", 10800), ("1 dzień temu", 86400), ("4 dni temu", 345600),
            ("3 tygodnie temu", 1814400), ("1 miesiąc temu", 2592000), ("6 miesięcy temu", 15552000),
            ("1 rok temu", 31536000), ("3 lata temu", 94608000), ("12 lat temu", 378432000),
            ("Transmisja odbyła się 47 minut temu", 2820), ("20 ore fa", 72000), ("1 ora fa", 3600),
            ("1 giorno fa", 86400), ("Trasmesso in streaming 2 giorni fa", 172800), ("2 settimane fa", 1209600),
            ("3 mesi fa", 7776000), ("1 anno fa", 31536000), ("2 h fa", 7200), ("1 g fa", 86400),
            ("2 gg fa", 172800), ("1 settimana fa", 604800), ("2 sett fa", 1209600), ("قبل 6 ساعات", 21600),
            ("قبل ساعة واحدة", 3600), ("قبل ساعتين", 7200), ("قبل 20 ساعة", 72000), ("منذ يومين", 172800),
            ("قبل يوم واحد", 86400), ("قبل 3 أيام", 259200), ("قبل 15 يومًا", 1296000), ("قبل 45 دقيقة", 2700),
            ("قبل 5 دقائق", 300), ("قبل دقيقتين", 120), ("قبل 30 ثانية", 30), ("قبل أسبوع واحد", 604800),
            ("قبل أسبوعين", 1209600), ("قبل 3 أسابيع", 1814400), ("قبل شهر واحد", 2592000),
            ("قبل شهرين", 5184000), ("قبل 4 أشهر", 10368000), ("قبل 11 شهرًا", 28512000),
            ("قبل سنة واحدة", 31536000), ("قبل سنتين", 63072000), ("قبل 5 سنوات", 157680000),
            ("قبل عامين", 63072000), ("تم البث المباشر قبل 3 ساعات", 10800), ("18\u{a0}min ago", 1080),
            ("20h ago", 72000), ("13d ago", 1123200), ("2w ago", 1209600), ("3mo ago", 7776000),
            ("1y ago", 31536000),
        ] {
            assert_eq!(age(text), Some(s), "{text}");
        }
        // short view counts, channels named like a short age, and words that start like a unit
        for text in ["297K", "310M", "1.2B", "7", "1D", "5W", "2Y", "3 settembre 2024", "1 settore", "2 giornali", "6.5 ألف مشاهدة", "قبل الظهر", "214M views"] {
            assert_eq!(age(text), None, "{text}");
        }
    }

    #[test]
    fn dates() {
        for (text, at) in [
            ("1970-01-01", 0), ("2024-02-29", 1_709_164_800), ("2024-03-01T00:00:00Z", 1_709_251_200),
            ("2026-12-01T03:00:05-08:00", 1_796_122_805), ("2026-12-01T11:00:05+00:00", 1_796_122_805), ("2026-12-01T20:00:05+09:00", 1_796_122_805),
        ] {
            assert_eq!(when(text), Some(at), "{text}");
        }
        for text in ["", "None", "2026-13-01", "yesterday"] { assert_eq!(when(text), None, "{text}"); }
    }

    #[test]
    fn lengths() {
        assert_eq!((clock("1:02:03"), clock(" 4:05"), clock("LIVE"), clock("12"), clock("1:234")), (3723, 245, 0, 0, 0));
    }

    #[test]
    fn days() {
        for d in ["1970-01-01", "2000-02-29", "2026-12-28", "2100-03-01"] { assert_eq!(when(d).map(date).as_deref(), Some(d)); }
    }
}
