// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! A streaming ZIP writer for the export archive.
//!
//! The writer never sees the file. For each entry the client asks for the
//! local header ([`ExportArchive::begin_entry`]), writes it, writes the
//! entry's bytes while passing every chunk to [`ExportArchive::update`],
//! then writes the data descriptor [`ExportArchive::end_entry`] returns.
//! [`ExportArchive::finish`] returns the central directory and the end
//! records. The writer counts every byte it returned or was told about, so
//! the offsets in the central directory are those of the client's file as
//! long as the client writes exactly those bytes in that order.
//!
//! Format choices:
//!
//! - **STORE only.** Photos and videos are already compressed; the JSON and
//!   HTML are small beside them.
//! - **General-purpose bit 3** (sizes and CRC in a data descriptor after the
//!   data), so an entry can be streamed without knowing its size, and
//!   **bit 11** (names are UTF-8).
//! - **ZIP64 when needed, the way Go's `archive/zip` does it**: the local
//!   header never carries a ZIP64 extra field; an entry whose size reaches
//!   `0xFFFFFFFF` gets a data descriptor with 8-byte sizes and a ZIP64 extra
//!   field in its central record, and so does an entry whose local header
//!   starts at or past `0xFFFFFFFF`; the ZIP64 end record and its locator are
//!   written when the entry count, the central directory size or its offset
//!   needs them. Readers that take sizes from the central directory (the
//!   system archive tools, `unzip`, 7-Zip) read every case.
//! - Times are the entry's modification time in UTC, in MS-DOS form,
//!   clamped to 1980..=2107.
//! - Entry names are refused when empty, absolute (`/` first, or a colon
//!   anywhere), with a backslash, NUL or control character, with an empty,
//!   `.` or `..` segment, ending with `/`, longer than 65535 bytes, or equal
//!   to an earlier name compared without ASCII case (two names that differ
//!   only by case are one file on the default macOS and Windows file
//!   systems).

use std::collections::HashSet;

use crate::error::ExportError;

const LOCAL_HEADER_SIG: u32 = 0x0403_4b50;
const CENTRAL_HEADER_SIG: u32 = 0x0201_4b50;
const DATA_DESCRIPTOR_SIG: u32 = 0x0807_4b50;
const ZIP64_END_SIG: u32 = 0x0606_4b50;
const ZIP64_LOCATOR_SIG: u32 = 0x0706_4b50;
const END_SIG: u32 = 0x0605_4b50;

/// "Version needed" for a plain entry (2.0).
const VERSION_PLAIN: u16 = 20;
/// "Version needed" for a ZIP64 entry or end record (4.5).
const VERSION_ZIP64: u16 = 45;
/// "Version made by": host 3 (Unix), so the external attributes below are a
/// Unix mode, spec version 4.5.
const VERSION_MADE_BY: u16 = (3 << 8) | VERSION_ZIP64;
/// Bit 3 (data descriptor) and bit 11 (UTF-8 names).
const FLAGS: u16 = 0x0808;
/// Method 0: stored.
const METHOD_STORE: u16 = 0;
/// A regular file readable by everyone, writable by its owner (`0o100644`).
const EXTERNAL_ATTRS: u32 = 0o100_644 << 16;
/// The ZIP64 extended information extra field id.
const ZIP64_EXTRA_ID: u16 = 0x0001;

const U32_MARK: u64 = 0xFFFF_FFFF;
const U16_MARK: u64 = 0xFFFF;

/// A streaming ZIP writer. See the module documentation.
#[derive(Debug)]
pub struct ExportArchive {
    /// Bytes the client has written so far (plus the start offset).
    offset: u64,
    entries: Vec<CentralRecord>,
    names_folded: HashSet<String>,
    open: Option<OpenEntry>,
    finished: bool,
}

#[derive(Debug)]
struct OpenEntry {
    name: String,
    dos_time: u16,
    dos_date: u16,
    local_offset: u64,
    hasher: crc32fast::Hasher,
    size: u64,
}

#[derive(Debug)]
struct CentralRecord {
    name: String,
    dos_time: u16,
    dos_date: u16,
    crc: u32,
    size: u64,
    local_offset: u64,
}

impl Default for ExportArchive {
    fn default() -> Self {
        Self::new()
    }
}

impl ExportArchive {
    /// A new, empty archive whose first byte is the first byte of the file.
    #[must_use]
    pub fn new() -> Self {
        Self::with_start_offset(0)
    }

    /// A new archive whose first byte will be written at `offset` in the
    /// file (the archive is appended after `offset` other bytes). Also how
    /// the tests reach the ZIP64 offset path without writing 4 GiB.
    #[doc(hidden)]
    #[must_use]
    pub fn with_start_offset(offset: u64) -> Self {
        Self {
            offset,
            entries: Vec::new(),
            names_folded: HashSet::new(),
            open: None,
            finished: false,
        }
    }

    /// Begin an entry named `path` (a `/`-separated path inside the
    /// archive) modified at `modified_unix_ms`. Returns the local header the
    /// client writes before the entry's bytes.
    ///
    /// # Errors
    ///
    /// [`ExportError::Finished`], [`ExportError::EntryOpen`], a path refusal
    /// (see the module documentation) or [`ExportError::SizeOverflow`].
    pub fn begin_entry(
        &mut self,
        path: &str,
        modified_unix_ms: i64,
    ) -> Result<Vec<u8>, ExportError> {
        if self.finished {
            return Err(ExportError::Finished);
        }
        if self.open.is_some() {
            return Err(ExportError::EntryOpen);
        }
        check_path(path)?;
        let folded = path.to_ascii_lowercase();
        if self.names_folded.contains(&folded) {
            return Err(ExportError::PathDuplicate);
        }
        let name_len = u16::try_from(path.len()).map_err(|_| ExportError::PathTooLong)?;
        let (dos_time, dos_date) = dos_date_time(modified_unix_ms);

        let mut out = Vec::with_capacity(30 + path.len());
        put_u32(&mut out, LOCAL_HEADER_SIG);
        put_u16(&mut out, VERSION_PLAIN);
        put_u16(&mut out, FLAGS);
        put_u16(&mut out, METHOD_STORE);
        put_u16(&mut out, dos_time);
        put_u16(&mut out, dos_date);
        put_u32(&mut out, 0); // CRC: in the data descriptor.
        put_u32(&mut out, 0); // Compressed size: in the data descriptor.
        put_u32(&mut out, 0); // Uncompressed size: in the data descriptor.
        put_u16(&mut out, name_len);
        put_u16(&mut out, 0); // No extra field.
        out.extend_from_slice(path.as_bytes());

        let local_offset = self.offset;
        self.offset = add(self.offset, out.len() as u64)?;
        self.names_folded.insert(folded);
        self.open = Some(OpenEntry {
            name: path.to_owned(),
            dos_time,
            dos_date,
            local_offset,
            hasher: crc32fast::Hasher::new(),
            size: 0,
        });
        Ok(out)
    }

    /// Account for `chunk`, which the client writes itself, as the next
    /// bytes of the open entry.
    ///
    /// # Errors
    ///
    /// [`ExportError::NoEntryOpen`], [`ExportError::Finished`] or
    /// [`ExportError::SizeOverflow`].
    pub fn update(&mut self, chunk: &[u8]) -> Result<(), ExportError> {
        if self.finished {
            return Err(ExportError::Finished);
        }
        let entry = self.open.as_mut().ok_or(ExportError::NoEntryOpen)?;
        let len = chunk.len() as u64;
        let size = add(entry.size, len)?;
        let offset = add(self.offset, len)?;
        entry.hasher.update(chunk);
        entry.size = size;
        self.offset = offset;
        Ok(())
    }

    /// End the open entry. Returns the data descriptor the client writes
    /// after the entry's bytes.
    ///
    /// # Errors
    ///
    /// [`ExportError::NoEntryOpen`], [`ExportError::Finished`] or
    /// [`ExportError::SizeOverflow`].
    pub fn end_entry(&mut self) -> Result<Vec<u8>, ExportError> {
        if self.finished {
            return Err(ExportError::Finished);
        }
        let entry = self.open.take().ok_or(ExportError::NoEntryOpen)?;
        let crc = entry.hasher.finalize();
        let wide = entry.size >= U32_MARK;
        let mut out = Vec::with_capacity(24);
        put_u32(&mut out, DATA_DESCRIPTOR_SIG);
        put_u32(&mut out, crc);
        if wide {
            put_u64(&mut out, entry.size);
            put_u64(&mut out, entry.size);
        } else {
            put_u32(&mut out, low32(entry.size));
            put_u32(&mut out, low32(entry.size));
        }
        self.offset = add(self.offset, out.len() as u64)?;
        self.entries.push(CentralRecord {
            name: entry.name,
            dos_time: entry.dos_time,
            dos_date: entry.dos_date,
            crc,
            size: entry.size,
            local_offset: entry.local_offset,
        });
        Ok(out)
    }

    /// Finish the archive. Returns the central directory and the end
    /// records, the last bytes of the file. After this every call is
    /// refused.
    ///
    /// # Errors
    ///
    /// [`ExportError::EntryOpen`] while an entry is open,
    /// [`ExportError::Finished`] on a second call, or
    /// [`ExportError::SizeOverflow`].
    pub fn finish(&mut self) -> Result<Vec<u8>, ExportError> {
        if self.finished {
            return Err(ExportError::Finished);
        }
        if self.open.is_some() {
            return Err(ExportError::EntryOpen);
        }
        let cd_offset = self.offset;
        let mut out = Vec::new();
        for record in &self.entries {
            write_central_record(&mut out, record)?;
        }
        let cd_size = out.len() as u64;
        let count = self.entries.len() as u64;
        let zip64_end = count >= U16_MARK || cd_size >= U32_MARK || cd_offset >= U32_MARK;
        if zip64_end {
            let zip64_end_offset = add(cd_offset, cd_size)?;
            put_u32(&mut out, ZIP64_END_SIG);
            put_u64(&mut out, 44); // Size of the rest of this record.
            put_u16(&mut out, VERSION_MADE_BY);
            put_u16(&mut out, VERSION_ZIP64);
            put_u32(&mut out, 0); // This disk.
            put_u32(&mut out, 0); // Disk with the central directory.
            put_u64(&mut out, count);
            put_u64(&mut out, count);
            put_u64(&mut out, cd_size);
            put_u64(&mut out, cd_offset);
            put_u32(&mut out, ZIP64_LOCATOR_SIG);
            put_u32(&mut out, 0); // Disk with the ZIP64 end record.
            put_u64(&mut out, zip64_end_offset);
            put_u32(&mut out, 1); // Total disks.
        }
        put_u32(&mut out, END_SIG);
        put_u16(&mut out, 0);
        put_u16(&mut out, 0);
        let count16 = if count >= U16_MARK {
            0xFFFF
        } else {
            u16::try_from(count).map_err(|_| ExportError::SizeOverflow)?
        };
        put_u16(&mut out, count16);
        put_u16(&mut out, count16);
        put_u32(&mut out, mark32(cd_size));
        put_u32(&mut out, mark32(cd_offset));
        put_u16(&mut out, 0); // No comment.
        self.offset = add(self.offset, out.len() as u64)?;
        self.finished = true;
        Ok(out)
    }

    /// The number of bytes the client has written so far, counted from the
    /// start offset.
    #[must_use]
    pub const fn bytes_written(&self) -> u64 {
        self.offset
    }

    /// Test hook: pretend `extra` more bytes went into the open entry
    /// without touching the CRC, to reach the 8-byte size path.
    #[cfg(test)]
    pub(crate) fn pretend_entry_bytes(&mut self, extra: u64) {
        if let Some(entry) = self.open.as_mut() {
            entry.size += extra;
            self.offset += extra;
        }
    }
}

fn write_central_record(out: &mut Vec<u8>, record: &CentralRecord) -> Result<(), ExportError> {
    let wide_size = record.size >= U32_MARK;
    let wide_offset = record.local_offset >= U32_MARK;
    let mut extra = Vec::new();
    if wide_size || wide_offset {
        let mut body = Vec::with_capacity(24);
        if wide_size {
            put_u64(&mut body, record.size);
            put_u64(&mut body, record.size);
        }
        if wide_offset {
            put_u64(&mut body, record.local_offset);
        }
        put_u16(&mut extra, ZIP64_EXTRA_ID);
        put_u16(
            &mut extra,
            u16::try_from(body.len()).map_err(|_| ExportError::SizeOverflow)?,
        );
        extra.extend_from_slice(&body);
    }
    let name_len = u16::try_from(record.name.len()).map_err(|_| ExportError::PathTooLong)?;
    let extra_len = u16::try_from(extra.len()).map_err(|_| ExportError::SizeOverflow)?;
    put_u32(out, CENTRAL_HEADER_SIG);
    put_u16(out, VERSION_MADE_BY);
    put_u16(
        out,
        if wide_size || wide_offset {
            VERSION_ZIP64
        } else {
            VERSION_PLAIN
        },
    );
    put_u16(out, FLAGS);
    put_u16(out, METHOD_STORE);
    put_u16(out, record.dos_time);
    put_u16(out, record.dos_date);
    put_u32(out, record.crc);
    put_u32(out, mark32(record.size));
    put_u32(out, mark32(record.size));
    put_u16(out, name_len);
    put_u16(out, extra_len);
    put_u16(out, 0); // No comment.
    put_u16(out, 0); // Disk number start.
    put_u16(out, 0); // Internal attributes.
    put_u32(out, EXTERNAL_ATTRS);
    put_u32(out, mark32(record.local_offset));
    out.extend_from_slice(record.name.as_bytes());
    out.extend_from_slice(&extra);
    Ok(())
}

/// Refuse a path the archive must not hold. See the module documentation.
fn check_path(path: &str) -> Result<(), ExportError> {
    if path.is_empty() {
        return Err(ExportError::PathEmpty);
    }
    if path.len() > usize::from(u16::MAX) {
        return Err(ExportError::PathTooLong);
    }
    if path.starts_with('/') || path.contains(':') {
        return Err(ExportError::PathAbsolute);
    }
    if path.chars().any(|c| c == '\\' || c.is_control()) {
        return Err(ExportError::PathBadCharacter);
    }
    if path
        .split('/')
        .any(|segment| segment.is_empty() || segment == "." || segment == "..")
    {
        return Err(ExportError::PathDotSegment);
    }
    Ok(())
}

/// MS-DOS time and date of a UNIX millisecond time, in UTC, clamped to the
/// range the format holds (1980-01-01 to 2107-12-31).
fn dos_date_time(unix_ms: i64) -> (u16, u16) {
    // 1980-01-01T00:00:00Z and 2107-12-31T23:59:58Z.
    const MIN_SECS: i64 = 315_532_800;
    const MAX_SECS: i64 = 4_354_819_198;
    let secs = unix_ms.div_euclid(1000).clamp(MIN_SECS, MAX_SECS);
    let days = secs.div_euclid(86_400);
    let rem = secs.rem_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    let hour = rem / 3600;
    let minute = (rem % 3600) / 60;
    let second = rem % 60;
    let time = (hour << 11) | (minute << 5) | (second / 2);
    let date = ((year - 1980) << 9) | (month << 5) | day;
    (
        u16::try_from(time).unwrap_or(0),
        u16::try_from(date).unwrap_or(0),
    )
}

/// Proleptic Gregorian date of a day count since 1970-01-01 (Howard
/// Hinnant's `civil_from_days`).
const fn civil_from_days(days: i64) -> (i64, i64, i64) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn add(a: u64, b: u64) -> Result<u64, ExportError> {
    a.checked_add(b).ok_or(ExportError::SizeOverflow)
}

/// The 32-bit field value: the number itself, or the ZIP64 marker.
fn mark32(v: u64) -> u32 {
    if v >= U32_MARK {
        0xFFFF_FFFF
    } else {
        low32(v)
    }
}

fn low32(v: u64) -> u32 {
    u32::try_from(v & U32_MARK).unwrap_or(u32::MAX)
}

fn put_u16(out: &mut Vec<u8>, v: u16) {
    out.extend_from_slice(&v.to_le_bytes());
}

fn put_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}

fn put_u64(out: &mut Vec<u8>, v: u64) {
    out.extend_from_slice(&v.to_le_bytes());
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::zip_test_reader::{read_archive, ReadEntry};
    use proptest::prelude::*;

    /// Write a whole archive the way a client does, chunking each entry's
    /// data at the given sizes.
    fn build(entries: &[(String, Vec<u8>)], chunk: usize, start: u64) -> Vec<u8> {
        let mut zip = ExportArchive::with_start_offset(start);
        let mut file = Vec::new();
        for (name, data) in entries {
            file.extend(zip.begin_entry(name, 1_796_219_130_000).unwrap());
            for part in data.chunks(chunk.max(1)) {
                zip.update(part).unwrap();
                file.extend_from_slice(part);
            }
            file.extend(zip.end_entry().unwrap());
        }
        file.extend(zip.finish().unwrap());
        assert_eq!(zip.bytes_written(), start + file.len() as u64);
        file
    }

    #[test]
    fn an_empty_archive_is_only_the_end_record() {
        let file = build(&[], 1, 0);
        assert_eq!(file.len(), 22);
        assert!(read_archive(&file, 0).unwrap().is_empty());
    }

    #[test]
    fn a_small_archive_reads_back() {
        let entries = vec![
            ("README.txt".to_owned(), b"hello".to_vec()),
            ("chats/1-Anna.json".to_owned(), b"{}".to_vec()),
            ("media/1/photo.jpg".to_owned(), vec![0xAB; 3000]),
            ("empty".to_owned(), Vec::new()),
        ];
        let file = build(&entries, 7, 0);
        let read = read_archive(&file, 0).unwrap();
        assert_eq!(
            read,
            entries
                .iter()
                .map(|(n, d)| ReadEntry {
                    name: n.clone(),
                    data: d.clone()
                })
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn a_start_offset_past_four_gib_uses_zip64_offsets_and_end_records() {
        let start = 5 * (1u64 << 30);
        let entries = vec![
            ("a.txt".to_owned(), b"first".to_vec()),
            ("b.txt".to_owned(), b"second".to_vec()),
        ];
        let file = build(&entries, 3, start);
        // The end record holds markers, so a ZIP64 end record must exist.
        assert_eq!(
            &file[file.len() - 22..file.len() - 18],
            &END_SIG.to_le_bytes()
        );
        assert!(file.windows(4).any(|w| w == ZIP64_END_SIG.to_le_bytes()));
        let read = read_archive(&file, start).unwrap();
        assert_eq!(read.len(), 2);
        assert_eq!(read[1].data, b"second");
    }

    #[test]
    fn an_entry_of_four_gib_gets_wide_sizes() {
        let mut zip = ExportArchive::new();
        let mut file = zip.begin_entry("big.bin", 0).unwrap();
        zip.pretend_entry_bytes(5 * (1u64 << 30));
        let descriptor = zip.end_entry().unwrap();
        assert_eq!(descriptor.len(), 24);
        assert_eq!(
            u64::from_le_bytes(descriptor[8..16].try_into().unwrap()),
            5 * (1u64 << 30)
        );
        let tail = zip.finish().unwrap();
        // Central record: the size fields hold markers and a ZIP64 extra
        // field carries the real ones.
        assert_eq!(&tail[0..4], &CENTRAL_HEADER_SIG.to_le_bytes());
        assert_eq!(&tail[20..28], &[0xFF; 8]);
        let name_len = usize::from(u16::from_le_bytes([tail[28], tail[29]]));
        let extra = &tail[46 + name_len..];
        assert_eq!(u16::from_le_bytes([extra[0], extra[1]]), ZIP64_EXTRA_ID);
        assert_eq!(u16::from_le_bytes([extra[2], extra[3]]), 16);
        assert_eq!(
            u64::from_le_bytes(extra[4..12].try_into().unwrap()),
            5 * (1u64 << 30)
        );
        file.clear();
    }

    #[test]
    fn more_than_65534_entries_use_the_zip64_end_record() {
        let entries: Vec<(String, Vec<u8>)> = (0..65_536)
            .map(|i| (format!("m/{i}"), Vec::new()))
            .collect();
        let file = build(&entries, 1, 0);
        let read = read_archive(&file, 0).unwrap();
        assert_eq!(read.len(), 65_536);
        assert_eq!(read[65_535].name, "m/65535");
    }

    #[test]
    fn paths_are_checked() {
        let mut zip = ExportArchive::new();
        for (path, code) in [
            ("", "path-empty"),
            ("/etc/passwd", "path-absolute"),
            ("C:/x", "path-absolute"),
            ("a/../b", "path-dot-segment"),
            ("./a", "path-dot-segment"),
            ("a//b", "path-dot-segment"),
            ("a/", "path-dot-segment"),
            ("a\\b", "path-bad-character"),
            ("a\0b", "path-bad-character"),
            ("a\nb", "path-bad-character"),
        ] {
            assert_eq!(
                zip.begin_entry(path, 0).unwrap_err().code(),
                code,
                "{path:?}"
            );
        }
        assert_eq!(
            zip.begin_entry(&"a".repeat(65_536), 0).unwrap_err().code(),
            "path-too-long"
        );
    }

    #[test]
    fn the_call_order_is_enforced() {
        let mut zip = ExportArchive::new();
        assert_eq!(zip.update(b"x").unwrap_err(), ExportError::NoEntryOpen);
        assert_eq!(zip.end_entry().unwrap_err(), ExportError::NoEntryOpen);
        zip.begin_entry("A.txt", 0).unwrap();
        assert_eq!(zip.begin_entry("b", 0).unwrap_err(), ExportError::EntryOpen);
        assert_eq!(zip.finish().unwrap_err(), ExportError::EntryOpen);
        zip.end_entry().unwrap();
        assert_eq!(
            zip.begin_entry("a.TXT", 0).unwrap_err(),
            ExportError::PathDuplicate
        );
        zip.finish().unwrap();
        assert_eq!(zip.finish().unwrap_err(), ExportError::Finished);
        assert_eq!(zip.begin_entry("c", 0).unwrap_err(), ExportError::Finished);
        assert_eq!(zip.update(b"x").unwrap_err(), ExportError::Finished);
    }

    #[test]
    fn dos_times_are_utc_and_clamped() {
        // 2026-12-02T13:45:30Z.
        let (time, date) = dos_date_time(1_796_219_130_000);
        assert_eq!(date, ((2026 - 1980) << 9) | (12 << 5) | 2);
        assert_eq!(time, (13 << 11) | (45 << 5) | 15);
        assert_eq!(dos_date_time(0), (0, 1 << 5 | 1));
        assert_eq!(dos_date_time(i64::MIN), (0, 1 << 5 | 1));
        let (_, max_date) = dos_date_time(i64::MAX);
        assert_eq!(max_date >> 9, 2107 - 1980);
    }

    fn name_strategy() -> impl Strategy<Value = String> {
        proptest::collection::vec("[a-zA-Z0-9 _.-]{1,12}", 1..4).prop_map(|segs| {
            segs.into_iter()
                .map(|s| {
                    if s == "." || s == ".." {
                        "x".to_owned()
                    } else {
                        s
                    }
                })
                .collect::<Vec<_>>()
                .join("/")
        })
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(64))]

        #[test]
        fn any_archive_reads_back(
            raw in proptest::collection::vec(
                (name_strategy(), proptest::collection::vec(any::<u8>(), 0..2048)),
                0..12,
            ),
            chunk in 1usize..700,
            start in prop_oneof![Just(0u64), Just(5u64 << 30), 0u64..10_000],
        ) {
            let mut seen = HashSet::new();
            let entries: Vec<_> = raw
                .into_iter()
                .filter(|(n, _)| seen.insert(n.to_ascii_lowercase()))
                .collect();
            let file = build(&entries, chunk, start);
            let read = read_archive(&file, start).unwrap();
            prop_assert_eq!(read.len(), entries.len());
            for (r, (n, d)) in read.iter().zip(entries.iter()) {
                prop_assert_eq!(&r.name, n);
                prop_assert_eq!(&r.data, d);
            }
        }
    }
}
