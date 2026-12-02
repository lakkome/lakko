// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! A small, strict ZIP reader used only by the tests: it reads what
//! [`crate::ExportArchive`] writes from the end records through the central
//! directory, and checks each local header, the stored bytes, the CRC-32 and
//! the data descriptor against the central record. `base` is the offset the
//! archive's first byte sits at in the (imagined) file.

#![allow(
    clippy::unwrap_used,
    clippy::missing_panics_doc,
    clippy::too_many_lines
)]

use crc32fast::Hasher;

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ReadEntry {
    pub(crate) name: String,
    pub(crate) data: Vec<u8>,
}

fn u16_at(b: &[u8], at: usize) -> Result<u16, String> {
    b.get(at..at + 2)
        .map(|s| u16::from_le_bytes([s[0], s[1]]))
        .ok_or_else(|| format!("short read u16 at {at}"))
}

fn u32_at(b: &[u8], at: usize) -> Result<u32, String> {
    b.get(at..at + 4)
        .map(|s| u32::from_le_bytes(s.try_into().unwrap()))
        .ok_or_else(|| format!("short read u32 at {at}"))
}

fn u64_at(b: &[u8], at: usize) -> Result<u64, String> {
    b.get(at..at + 8)
        .map(|s| u64::from_le_bytes(s.try_into().unwrap()))
        .ok_or_else(|| format!("short read u64 at {at}"))
}

fn local(base: u64, file_offset: u64) -> Result<usize, String> {
    let rel = file_offset
        .checked_sub(base)
        .ok_or_else(|| format!("offset {file_offset} before base {base}"))?;
    usize::try_from(rel).map_err(|e| e.to_string())
}

pub(crate) fn read_archive(b: &[u8], base: u64) -> Result<Vec<ReadEntry>, String> {
    if b.len() < 22 {
        return Err("too short".into());
    }
    let end = b.len() - 22;
    if u32_at(b, end)? != 0x0605_4b50 {
        return Err("no end record".into());
    }
    let mut count = u64::from(u16_at(b, end + 10)?);
    let mut cd_size = u64::from(u32_at(b, end + 12)?);
    let mut cd_offset = u64::from(u32_at(b, end + 16)?);
    if u16_at(b, end + 20)? != 0 {
        return Err("comment".into());
    }
    if count == 0xFFFF || cd_size == 0xFFFF_FFFF || cd_offset == 0xFFFF_FFFF {
        let loc = end.checked_sub(20).ok_or("no locator")?;
        if u32_at(b, loc)? != 0x0706_4b50 {
            return Err("no ZIP64 locator".into());
        }
        let z = local(base, u64_at(b, loc + 8)?)?;
        if u32_at(b, z)? != 0x0606_4b50 || u64_at(b, z + 4)? != 44 {
            return Err("bad ZIP64 end record".into());
        }
        if z + 56 != loc {
            return Err("ZIP64 end record not before locator".into());
        }
        count = u64_at(b, z + 24)?;
        if u64_at(b, z + 32)? != count {
            return Err("ZIP64 counts differ".into());
        }
        cd_size = u64_at(b, z + 40)?;
        cd_offset = u64_at(b, z + 48)?;
        if local(base, cd_offset)? + usize::try_from(cd_size).unwrap() != z {
            return Err("central directory does not end at ZIP64 record".into());
        }
    } else if local(base, cd_offset)? + usize::try_from(cd_size).unwrap() != end {
        return Err("central directory does not end at end record".into());
    }

    let mut out = Vec::new();
    let mut at = local(base, cd_offset)?;
    let mut expected_next_local = base;
    for _ in 0..count {
        if u32_at(b, at)? != 0x0201_4b50 {
            return Err(format!("no central header at {at}"));
        }
        if u16_at(b, at + 8)? != 0x0808 || u16_at(b, at + 10)? != 0 {
            return Err("flags or method".into());
        }
        let crc = u32_at(b, at + 16)?;
        let mut csize = u64::from(u32_at(b, at + 20)?);
        let mut usize_ = u64::from(u32_at(b, at + 24)?);
        let name_len = usize::from(u16_at(b, at + 28)?);
        let extra_len = usize::from(u16_at(b, at + 30)?);
        let comment_len = usize::from(u16_at(b, at + 32)?);
        let mut offset = u64::from(u32_at(b, at + 42)?);
        let name_bytes = b.get(at + 46..at + 46 + name_len).ok_or("name")?;
        let name = String::from_utf8(name_bytes.to_vec()).map_err(|e| e.to_string())?;
        let extra = b
            .get(at + 46 + name_len..at + 46 + name_len + extra_len)
            .ok_or("extra")?;
        let needs = usize::from(usize_ == 0xFFFF_FFFF) * 8
            + usize::from(csize == 0xFFFF_FFFF) * 8
            + usize::from(offset == 0xFFFF_FFFF) * 8;
        if needs > 0 {
            if u16_at(extra, 0)? != 0x0001 || usize::from(u16_at(extra, 2)?) != needs {
                return Err("ZIP64 extra field".into());
            }
            let mut p = 4;
            if usize_ == 0xFFFF_FFFF {
                usize_ = u64_at(extra, p)?;
                p += 8;
            }
            if csize == 0xFFFF_FFFF {
                csize = u64_at(extra, p)?;
                p += 8;
            }
            if offset == 0xFFFF_FFFF {
                offset = u64_at(extra, p)?;
            }
        } else if !extra.is_empty() {
            return Err("unexpected extra".into());
        }
        if csize != usize_ {
            return Err("stored sizes differ".into());
        }
        if offset != expected_next_local {
            return Err("entries not contiguous".into());
        }
        at += 46 + name_len + extra_len + comment_len;

        // Local header.
        let l = local(base, offset)?;
        if u32_at(b, l)? != 0x0403_4b50 || u16_at(b, l + 6)? != 0x0808 || u16_at(b, l + 8)? != 0 {
            return Err("local header".into());
        }
        if u32_at(b, l + 14)? != 0 || u32_at(b, l + 18)? != 0 || u32_at(b, l + 22)? != 0 {
            return Err("local header sizes not deferred".into());
        }
        let lname = usize::from(u16_at(b, l + 26)?);
        let lextra = usize::from(u16_at(b, l + 28)?);
        if b.get(l + 30..l + 30 + lname) != Some(name_bytes) || lextra != 0 {
            return Err("local name".into());
        }
        let data_start = l + 30 + lname;
        let size = usize::try_from(usize_).unwrap();
        let data = b.get(data_start..data_start + size).ok_or("data")?.to_vec();
        let mut h = Hasher::new();
        h.update(&data);
        if h.finalize() != crc {
            return Err(format!("CRC of {name}"));
        }
        let d = data_start + size;
        if u32_at(b, d)? != 0x0807_4b50 || u32_at(b, d + 4)? != crc {
            return Err("data descriptor".into());
        }
        let dlen = if usize_ >= 0xFFFF_FFFF {
            if u64_at(b, d + 8)? != usize_ || u64_at(b, d + 16)? != usize_ {
                return Err("wide descriptor sizes".into());
            }
            24
        } else {
            if u64::from(u32_at(b, d + 8)?) != usize_ || u64::from(u32_at(b, d + 12)?) != usize_ {
                return Err("descriptor sizes".into());
            }
            16
        };
        expected_next_local = base + (d + dlen) as u64;
        out.push(ReadEntry { name, data });
    }
    if expected_next_local != cd_offset {
        return Err("gap before central directory".into());
    }
    Ok(out)
}
