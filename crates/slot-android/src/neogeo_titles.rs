//! Neo Geo shelf names. A `.neo` file is usually named after its MAME set
//! ("garou.neo", "kof98.neo"), which is no name for a shelf. The display title
//! comes from, in order: the built-in set table (`neogeo_titles.tsv`, official
//! English titles, clones wearing their parent's), the NAME field of the .neo
//! header (the Android scanner reads it; homebrew and renamed files carry
//! their own name there), then the file name itself. Display only: saves,
//! states, video-mode and label keys stay on the ROM's file stem.
//!
//! .neo header (Geolith geo_neo.c): `N E O 0x01`, six u32le ROM sizes, year
//! at 28, genre 32, screenshot 36, NGH 40, NAME 33 bytes at 44, MANUFACTURER
//! 17 bytes at 77; ROM data starts at 4096.
use std::collections::HashMap;
use std::sync::OnceLock;

const TABLE: &str = include_str!("neogeo_titles.tsv");
const NAME_AT: usize = 44;
const NAME_LEN: usize = 33;

fn table() -> &'static HashMap<&'static str, &'static str> {
    static MAP: OnceLock<HashMap<&'static str, &'static str>> = OnceLock::new();
    MAP.get_or_init(|| {
        TABLE.lines()
            .filter(|l| !l.starts_with('#') && !l.trim().is_empty())
            .filter_map(|l| l.split_once('\t'))
            .collect()
    })
}

/// The set a file stem names: the stem itself, lower case, or the known set
/// it ends with in brackets ("Stakes Winner 2 (stakwin2)").
fn set_of(stem: &str) -> Option<&'static str> {
    let lower = stem.trim().to_lowercase();
    let map = table();
    if let Some((set, _)) = map.get_key_value(lower.as_str()) {
        return Some(set);
    }
    let inner = lower.strip_suffix(')')?.rsplit_once('(')?.1.trim();
    map.get_key_value(inner).map(|(set, _)| *set)
}

/// The table's title for a file stem, when it names a known set.
pub fn table_title(stem: &str) -> Option<&'static str> {
    set_of(stem).and_then(|set| table().get(set).copied())
}

/// The NAME field of a .neo header (the first 77 bytes are enough), or None
/// when it is not a .neo, the field is empty, or it holds anything but
/// printable ASCII.
pub fn header_name(header: &[u8]) -> Option<String> {
    if header.len() < NAME_AT + NAME_LEN || header[..4] != [b'N', b'E', b'O', 1] {
        return None;
    }
    let field = &header[NAME_AT..NAME_AT + NAME_LEN];
    let end = field.iter().position(|&b| b == 0).unwrap_or(field.len());
    let text = &field[..end];
    if !text.iter().all(|b| (0x20..0x7f).contains(b)) {
        return None;
    }
    let name = std::str::from_utf8(text).ok()?.trim();
    (!name.is_empty()).then(|| name.to_owned())
}

/// The title a Neo Geo game shows: a known set's official title, else the
/// header's NAME (`header` is "" when none was read), else the file stem.
pub fn display_title(stem: &str, header: &str) -> String {
    if let Some(title) = table_title(stem) {
        return title.to_owned();
    }
    let header = header.trim();
    if !header.is_empty() {
        return header.to_owned();
    }
    stem.trim().to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn table_is_lowercase_unique_and_filled() {
        let mut seen = std::collections::HashSet::new();
        let mut rows = 0;
        for line in TABLE.lines().filter(|l| !l.starts_with('#') && !l.trim().is_empty()) {
            let (name, title) = line.split_once('\t').expect("name<TAB>title");
            assert_eq!(name, name.to_lowercase(), "{name} is not lower case");
            assert!(!name.is_empty() && !name.contains(char::is_whitespace), "{name:?}");
            assert!(seen.insert(name), "{name} twice");
            assert!(!title.trim().is_empty() && title == title.trim(), "{name} has no title");
            rows += 1;
        }
        assert!(rows >= 150, "only {rows} sets");
        assert_eq!(rows, table().len());
    }

    #[test]
    fn well_known_sets_have_their_official_titles() {
        for (set, title) in [
            ("garou", "Garou: Mark of the Wolves"),
            ("kof98", "The King of Fighters '98: The Slugfest"),
            ("mslug", "Metal Slug: Super Vehicle-001"),
            ("samsho2", "Samurai Shodown II"),
            ("lastbld2", "The Last Blade 2"),
            ("rbff2", "Real Bout Fatal Fury 2: The Newcomers"),
            ("vlinero", "V-Liner"),
        ] {
            assert_eq!(table_title(set), Some(title), "{set}");
        }
    }

    #[test]
    fn clones_wear_their_parents_title() {
        assert_eq!(table_title("garouh"), table_title("garou"));
        assert_eq!(table_title("kof98a"), table_title("kof98"));
        assert_eq!(table_title("mslug3h"), table_title("mslug3"));
        assert_eq!(table_title("samsho5h"), table_title("samsho5"));
    }

    #[test]
    fn a_stem_is_matched_without_case_or_with_its_set_in_brackets() {
        assert_eq!(table_title("GAROU"), table_title("garou"));
        assert_eq!(table_title("Stakes Winner 2 (stakwin2)"), Some("Stakes Winner 2"));
        assert_eq!(table_title("Some Game (nope)"), None);
        assert_eq!(table_title("Metal Slug (USA)"), None);
    }

    fn neo(name: &[u8]) -> Vec<u8> {
        let mut h = vec![0u8; 4096];
        h[..4].copy_from_slice(&[b'N', b'E', b'O', 1]);
        h[NAME_AT..NAME_AT + name.len()].copy_from_slice(name);
        h
    }

    #[test]
    fn header_name_reads_the_name_field() {
        assert_eq!(header_name(&neo(b"Garou - Mark of the Wolves")).as_deref(),
            Some("Garou - Mark of the Wolves"));
        assert_eq!(header_name(&neo(b"  Padded  ")).as_deref(), Some("Padded"));
        let full = [b'A'; NAME_LEN];
        assert_eq!(header_name(&neo(&full)).map(|n| n.len()), Some(NAME_LEN));
        // A name written to the end of its field stops there, before MANUFACTURER.
        let mut h = neo(&full);
        h[77] = b'S';
        assert_eq!(header_name(&h).map(|n| n.len()), Some(NAME_LEN));
    }

    #[test]
    fn header_name_refuses_what_is_not_a_name() {
        assert_eq!(header_name(&neo(b"")), None);
        assert_eq!(header_name(&neo(&[0xff, 0xfe, b'x'])), None);
        assert_eq!(header_name(&[0u8; 4096]), None);
        assert_eq!(header_name(b"NEO\x01"), None);
        let mut wrong_version = neo(b"Game");
        wrong_version[3] = 2;
        assert_eq!(header_name(&wrong_version), None);
    }

    #[test]
    fn display_title_prefers_the_table_then_the_header_then_the_stem() {
        assert_eq!(display_title("garou", "Garou - Mark of the Wo"), "Garou: Mark of the Wolves");
        assert_eq!(display_title("mygame", "My Homebrew"), "My Homebrew");
        assert_eq!(display_title("mygame", ""), "mygame");
        assert_eq!(display_title(" mygame ", "  "), "mygame");
    }
}
