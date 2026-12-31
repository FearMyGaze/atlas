//! Greece (Europe/Athens) timezone helpers.
//!
//! Greece observes EET (UTC+2) outside daylight saving time and EEST (UTC+3)
//! during EU summer time. EU summer time runs from 01:00 UTC on the last
//! Sunday of March until 01:00 UTC on the last Sunday of October.

use chrono::{DateTime, Datelike, Duration, FixedOffset, NaiveDate, Utc, Weekday};

fn last_sunday(year: i32, month: u32) -> NaiveDate {
    let (next_year, next_month) = if month == 12 {
        (year + 1, 1)
    } else {
        (year, month + 1)
    };
    let mut day =
        NaiveDate::from_ymd_opt(next_year, next_month, 1).expect("valid month") - Duration::days(1);
    while day.weekday() != Weekday::Sun {
        day -= Duration::days(1);
    }
    day
}

/// Returns the UTC offset used in Greece at the given UTC instant.
pub fn greece_offset_at(utc: DateTime<Utc>) -> FixedOffset {
    let year = utc.year();
    let dst_start = last_sunday(year, 3)
        .and_hms_opt(1, 0, 0)
        .expect("valid dst start");
    let dst_end = last_sunday(year, 10)
        .and_hms_opt(1, 0, 0)
        .expect("valid dst end");
    let naive = utc.naive_utc();
    let hours = if naive >= dst_start && naive < dst_end {
        3
    } else {
        2
    };
    FixedOffset::east_opt(hours * 3600).expect("valid greece offset")
}

/// Converts a UTC datetime to Greece local time.
pub fn greece_time(utc: DateTime<Utc>) -> DateTime<FixedOffset> {
    utc.with_timezone(&greece_offset_at(utc))
}

/// Returns the current time in Greece.
pub fn now_greece() -> DateTime<FixedOffset> {
    greece_time(Utc::now())
}

/// Formats a UTC datetime in Greece time as RFC3339 with milliseconds.
pub fn format_greece(utc: DateTime<Utc>) -> String {
    greece_time(utc)
        .format("%Y-%m-%dT%H:%M:%S%.3f%:z")
        .to_string()
}

/// Returns the current time formatted in Greece time.
pub fn now_greece_string() -> String {
    now_greece().format("%Y-%m-%dT%H:%M:%S%.3f%:z").to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::TimeZone;

    #[test]
    fn greece_uses_eet_and_eest() {
        let winter = Utc.with_ymd_and_hms(2026, 1, 15, 12, 0, 0).unwrap();
        assert_eq!(greece_offset_at(winter).local_minus_utc(), 2 * 3600);
        assert_eq!(format_greece(winter), "2026-01-15T14:00:00.000+02:00");

        let summer = Utc.with_ymd_and_hms(2026, 7, 15, 12, 0, 0).unwrap();
        assert_eq!(greece_offset_at(summer).local_minus_utc(), 3 * 3600);
        assert_eq!(format_greece(summer), "2026-07-15T15:00:00.000+03:00");
    }

    #[test]
    fn greece_dst_boundaries() {
        // Last Sunday of March 2026 is March 29; 01:00 UTC switches to EEST.
        let before = Utc.with_ymd_and_hms(2026, 3, 29, 0, 59, 59).unwrap();
        let after = Utc.with_ymd_and_hms(2026, 3, 29, 1, 0, 0).unwrap();
        assert_eq!(greece_offset_at(before).local_minus_utc(), 2 * 3600);
        assert_eq!(greece_offset_at(after).local_minus_utc(), 3 * 3600);

        // Last Sunday of October 2026 is October 25; 01:00 UTC switches to EET.
        let before = Utc.with_ymd_and_hms(2026, 10, 25, 0, 59, 59).unwrap();
        let after = Utc.with_ymd_and_hms(2026, 10, 25, 1, 0, 0).unwrap();
        assert_eq!(greece_offset_at(before).local_minus_utc(), 3 * 3600);
        assert_eq!(greece_offset_at(after).local_minus_utc(), 2 * 3600);
    }
}
