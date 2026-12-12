//! Feature 7.4: a whole Omarchy `colors.toml` from the few colours the phone
//! picked out of a photo (most prominent first). Pure; `files` receives the
//! photo and `Desktop::apply_photo_theme` writes and switches to the theme.
//!
//! The most prominent colour sets the mode (light only when it is clearly
//! light) and tints the backgrounds and foregrounds. The accent is the most
//! vivid colour, the terminal colours keep their usual hues at the photo's
//! saturation, pulled toward a picked colour that is near them. Every
//! colour is then moved away from the background until it reads on it:
//! `foreground` 7:1, `dark_foreground` 4.5:1, the accent and the terminal
//! colours 3:1, `foreground` on `selection` 4.5:1 (the rules
//! `omarchy agent look theme` checks).

use std::{fs, io, path::Path};

/// The name `omarchy-theme-set` is given; Omarchy turns it into the theme's
/// directory, `DIR`.
pub const NAME: &str = "Omnilink Photo";
pub const DIR: &str = "omnilink-photo";

/// Writes the theme into `omarchy` (`~/.config/omarchy`): `colors.toml` and
/// the photo as `backgrounds/1-photo.jpg` in `themes/DIR`, replacing the
/// previous photo theme whole and touching no other. It is built in a hidden
/// sibling of `themes` (a hidden folder in `themes` would be listed as a
/// theme) and renamed into place.
pub fn install(omarchy: &Path, colors: &str, photo: &Path) -> io::Result<()> {
    let themes = omarchy.join("themes");
    fs::create_dir_all(&themes)?;
    let new = omarchy.join(format!(".{DIR}.new"));
    let old = omarchy.join(format!(".{DIR}.old"));
    for leftover in [&new, &old] {
        match fs::remove_dir_all(leftover) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => {}
        }
    }
    fs::create_dir_all(new.join("backgrounds"))?;
    fs::write(new.join("colors.toml"), colors)?;
    fs::copy(photo, new.join("backgrounds/1-photo.jpg"))?;
    let target = themes.join(DIR);
    // ponytail: two renames, so the theme is missing for an instant;
    // renameat2(RENAME_EXCHANGE) if Omarchy ever reads it at that moment.
    match fs::rename(&target, &old) {
        Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
        _ => {}
    }
    fs::rename(&new, &target)?;
    let _ = fs::remove_dir_all(&old);
    Ok(())
}

/// Whether the phone's colours are usable: 1 to 8 lower-case `#rrggbb`.
pub fn valid(colors: &[String]) -> bool {
    (1..=8).contains(&colors.len())
        && colors.iter().all(|c| {
            c.len() == 7
                && c.starts_with('#')
                && c[1..]
                    .bytes()
                    .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
        })
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct Hsl {
    /// Degrees, 0..360.
    h: f64,
    s: f64,
    l: f64,
}

type Rgb = [f64; 3];

fn parse(hex: &str) -> Rgb {
    let byte = |i: usize| u8::from_str_radix(&hex[i..i + 2], 16).unwrap_or(0) as f64 / 255.0;
    [byte(1), byte(3), byte(5)]
}

fn hex(rgb: Rgb) -> String {
    let byte = |v: f64| (v.clamp(0.0, 1.0) * 255.0).round() as u8;
    format!(
        "#{:02x}{:02x}{:02x}",
        byte(rgb[0]),
        byte(rgb[1]),
        byte(rgb[2])
    )
}

fn to_hsl([r, g, b]: Rgb) -> Hsl {
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let l = (max + min) / 2.0;
    let d = max - min;
    if d < 1e-9 {
        return Hsl { h: 0.0, s: 0.0, l };
    }
    let s = d / (1.0 - (2.0 * l - 1.0).abs());
    let h = if max == r {
        60.0 * ((g - b) / d).rem_euclid(6.0)
    } else if max == g {
        60.0 * ((b - r) / d + 2.0)
    } else {
        60.0 * ((r - g) / d + 4.0)
    };
    Hsl { h, s, l }
}

fn to_rgb(Hsl { h, s, l }: Hsl) -> Rgb {
    let (s, l) = (s.clamp(0.0, 1.0), l.clamp(0.0, 1.0));
    let c = (1.0 - (2.0 * l - 1.0).abs()) * s;
    let h = h.rem_euclid(360.0) / 60.0;
    let x = c * (1.0 - (h % 2.0 - 1.0).abs());
    let [r, g, b] = match h as u32 {
        0 => [c, x, 0.0],
        1 => [x, c, 0.0],
        2 => [0.0, c, x],
        3 => [0.0, x, c],
        4 => [x, 0.0, c],
        _ => [c, 0.0, x],
    };
    let m = l - c / 2.0;
    [r + m, g + m, b + m]
}

/// WCAG relative luminance.
fn luminance(hex: &str) -> f64 {
    let lin = |v: f64| match v <= 0.03928 {
        true => v / 12.92,
        false => ((v + 0.055) / 1.055).powf(2.4),
    };
    let [r, g, b] = parse(hex);
    0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
}

/// WCAG contrast ratio, 1 to 21.
pub fn contrast(a: &str, b: &str) -> f64 {
    let (a, b) = (luminance(a), luminance(b));
    (a.max(b) + 0.05) / (a.min(b) + 0.05)
}

/// Shortest signed distance from hue `a` to hue `b`, -180..180.
fn hue_diff(a: f64, b: f64) -> f64 {
    (b - a + 540.0).rem_euclid(360.0) - 180.0
}

/// `a` mixed with `b`, `t` of the way to `b`.
fn mix(a: &str, b: &str, t: f64) -> String {
    let (a, b) = (parse(a), parse(b));
    hex([0, 1, 2].map(|i| a[i] + (b[i] - a[i]) * t))
}

struct Palette {
    dark: bool,
    background: String,
}

impl Palette {
    /// `color` made lighter (dark mode) or darker (light mode) until it has
    /// `min` contrast on the background. Black and white always get there.
    fn fit(&self, mut color: Hsl, min: f64) -> String {
        loop {
            let hex = hex(to_rgb(color));
            let done = color.l <= 0.0 || color.l >= 1.0;
            if contrast(&hex, &self.background) >= min || done {
                return hex;
            }
            color.l = match self.dark {
                true => (color.l + 0.01).min(1.0),
                false => (color.l - 0.01).max(0.0),
            };
        }
    }

    /// The lightness to start a colour at: `dark` in dark mode, else `light`.
    fn pick(&self, dark: f64, light: f64) -> f64 {
        if self.dark { dark } else { light }
    }
}

/// Usual terminal hues, nudged toward a picked colour near them.
const HUES: [(&str, f64); 7] = [
    ("red", 0.0),
    ("yellow", 50.0),
    ("orange", 28.0),
    ("green", 130.0),
    ("cyan", 185.0),
    ("blue", 215.0),
    ("magenta", 290.0),
];

/// The `colors.toml` of a theme made from `seeds` (valid per `valid`, most
/// prominent first).
pub fn colors_toml(seeds: &[String]) -> String {
    let seeds: Vec<Hsl> = seeds.iter().map(|s| to_hsl(parse(s))).collect();
    let main = seeds.first().copied().unwrap_or(Hsl {
        h: 0.0,
        s: 0.0,
        l: 0.0,
    });
    let dark = luminance(&hex(to_rgb(main))) < 0.5;
    // A grey photo has no hue to speak of; a cool grey looks deliberate.
    let grey = main.s < 0.08;
    let hue = if grey { 220.0 } else { main.h };
    let tint = if grey { 0.06 } else { main.s.min(1.0) * 0.3 }.min(0.22);

    let surface = |l: f64| hex(to_rgb(Hsl { h: hue, s: tint, l }));
    let (background, dark_background, darker_background, lighter_background) = match dark {
        true => (surface(0.11), surface(0.085), surface(0.06), surface(0.16)),
        false => (surface(0.95), surface(0.91), surface(0.87), surface(0.88)),
    };
    let p = Palette {
        dark,
        background: background.clone(),
    };
    let ink = |l: f64, min: f64| {
        let s = tint.min(0.15);
        p.fit(Hsl { h: hue, s, l }, min)
    };
    let foreground = ink(p.pick(0.84, 0.2), 7.0);
    let light_foreground = ink(p.pick(0.89, 0.15), 7.5);
    let bright_foreground = ink(p.pick(0.95, 0.08), 9.0);
    let dark_foreground = ink(p.pick(0.55, 0.45), 4.5);

    // The most vivid picked colour, if any has colour at all.
    let chroma = |c: &Hsl| c.s * (1.0 - (2.0 * c.l - 1.0).abs());
    let vivid = seeds
        .iter()
        .filter(|c| chroma(c) >= 0.12)
        .max_by(|a, b| chroma(a).total_cmp(&chroma(b)));
    let accent_seed = match vivid {
        Some(c) => Hsl {
            h: c.h,
            s: c.s.clamp(0.5, 0.85),
            l: c.l.clamp(p.pick(0.6, 0.35), p.pick(0.75, 0.5)),
        },
        None => Hsl {
            h: hue,
            s: if grey { 0.25 } else { 0.4 },
            l: p.pick(0.68, 0.42),
        },
    };
    let accent = p.fit(accent_seed, 3.0);

    // Selection behind text: a quarter of the accent, less if the text
    // would not read on it.
    let mut t = 0.3;
    let selection = loop {
        let selection = mix(&background, &accent, t);
        if contrast(&foreground, &selection) >= 4.5 || t <= 0.0 {
            break selection;
        }
        t -= 0.02;
    };
    let muted = mix(&background, &foreground, 0.3);

    // The photo's mood: its average saturation, kept usable.
    let mood = seeds.iter().map(|c| c.s).sum::<f64>() / seeds.len().max(1) as f64;
    let saturation = (0.3 + mood * 0.5).clamp(p.pick(0.35, 0.45), 0.75);
    let terminal = |base: f64, l: f64| {
        let near = seeds
            .iter()
            .filter(|c| chroma(c) >= 0.12)
            .map(|c| hue_diff(base, c.h))
            .filter(|d| d.abs() <= 20.0)
            .min_by(|a, b| a.abs().total_cmp(&b.abs()));
        let h = base + near.unwrap_or(0.0) * 0.5;
        Hsl {
            h,
            s: saturation,
            l,
        }
    };
    let mut normal = Vec::new();
    let mut bright = Vec::new();
    for (name, base) in HUES {
        let color = terminal(base, p.pick(0.64, 0.4));
        normal.push((name, p.fit(color, 3.0)));
        if name != "orange" {
            let lighter = Hsl {
                s: (color.s + 0.1).min(0.9),
                l: color.l + p.pick(0.1, 0.0),
                ..color
            };
            bright.push((name, p.fit(lighter, 3.0)));
        }
    }
    let brown = p.fit(
        Hsl {
            h: 25.0,
            s: saturation * 0.6,
            l: p.pick(0.42, 0.32),
        },
        3.0,
    );
    normal.push(("brown", brown));

    let mut out = String::from("# Made by OmniLink from a photo\n\n");
    out += &format!("mode = \"{}\"\n\n", if dark { "dark" } else { "light" });
    for (key, value) in [
        ("accent", &accent),
        ("selection", &selection),
        ("muted", &muted),
    ] {
        out += &format!("{key} = \"{value}\"\n");
    }
    out += "\n";
    for (key, value) in [
        ("background", &background),
        ("dark_background", &dark_background),
        ("darker_background", &darker_background),
        ("lighter_background", &lighter_background),
    ] {
        out += &format!("{key} = \"{value}\"\n");
    }
    out += "\n";
    for (key, value) in [
        ("foreground", &foreground),
        ("dark_foreground", &dark_foreground),
        ("light_foreground", &light_foreground),
        ("bright_foreground", &bright_foreground),
    ] {
        out += &format!("{key} = \"{value}\"\n");
    }
    out += "\n";
    for (key, value) in &normal {
        out += &format!("{key} = \"{value}\"\n");
    }
    out += "\n";
    for (key, value) in &bright {
        out += &format!("bright_{key} = \"{value}\"\n");
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    const KEYS: [&str; 26] = [
        "mode",
        "accent",
        "selection",
        "muted",
        "background",
        "dark_background",
        "darker_background",
        "lighter_background",
        "foreground",
        "dark_foreground",
        "light_foreground",
        "bright_foreground",
        "red",
        "yellow",
        "orange",
        "green",
        "cyan",
        "blue",
        "magenta",
        "brown",
        "bright_red",
        "bright_yellow",
        "bright_green",
        "bright_cyan",
        "bright_blue",
        "bright_magenta",
    ];

    fn seeds(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| s.to_string()).collect()
    }

    fn table(toml: &str) -> HashMap<String, String> {
        toml.lines()
            .filter(|l| !l.starts_with('#'))
            .filter_map(|l| l.split_once(" = "))
            .map(|(k, v)| (k.to_string(), v.trim_matches('"').to_string()))
            .collect()
    }

    /// Every key, valid hex, every contrast rule; returns the mode.
    fn check(list: &[String]) -> String {
        let toml = colors_toml(list);
        assert!(toml.starts_with("# Made by OmniLink from a photo\n"));
        let t = table(&toml);
        let keys = KEYS;
        assert_eq!(t.len(), keys.len(), "{toml}");
        for key in &keys {
            let value = t
                .get(*key)
                .unwrap_or_else(|| panic!("{key} missing: {toml}"));
            if *key != "mode" {
                assert!(valid(std::slice::from_ref(value)), "{key} = {value}");
            }
        }
        let bg = &t["background"];
        let at_least = |key: &str, min: f64| {
            let ratio = contrast(&t[key], bg);
            assert!(
                ratio >= min,
                "{key} {} on {bg}: {ratio:.2} for {list:?}",
                t[key]
            );
        };
        at_least("foreground", 7.0);
        at_least("light_foreground", 7.0);
        at_least("bright_foreground", 7.0);
        at_least("dark_foreground", 4.5);
        at_least("accent", 3.0);
        for key in &keys[12..] {
            at_least(key, 3.0);
        }
        let on_selection = contrast(&t["foreground"], &t["selection"]);
        assert!(
            on_selection >= 4.5,
            "foreground on selection {on_selection:.2}"
        );
        if t["mode"] == "dark" {
            for name in ["red", "yellow", "green", "cyan", "blue", "magenta"] {
                let bright = format!("bright_{name}");
                assert!(luminance(&t[&bright]) >= luminance(&t[name]), "{bright}");
            }
        }
        t["mode"].clone()
    }

    #[test]
    fn realistic_photos() {
        for (photo, list, mode) in [
            (
                "sunset",
                &["#2b1d3a", "#f08a4b", "#c2456b", "#ffd27f"][..],
                "dark",
            ),
            (
                "forest",
                &["#1f3a24", "#4f7a3a", "#a3b86c", "#3b2a1e"],
                "dark",
            ),
            (
                "ocean",
                &["#1b4f72", "#2e86c1", "#aed6f1", "#f4f6f7"],
                "dark",
            ),
            (
                "grey street",
                &["#6b6b6b", "#8a8a8a", "#3d3d3d", "#b0b0b0"],
                "dark",
            ),
            ("white wall", &["#ece9e2", "#d8d3c8", "#bfb8aa"], "light"),
            ("sky", &["#9cc8ec", "#ffffff", "#3a6ea5"], "light"),
            ("single colour", &["#c0392b"], "dark"),
            ("pure black", &["#000000"], "dark"),
            ("pure white", &["#ffffff"], "light"),
        ] {
            assert_eq!(check(&seeds(list)), mode, "{photo}");
        }
    }

    #[test]
    fn the_accent_comes_from_the_most_vivid_colour() {
        let t = table(&colors_toml(&seeds(&["#1f3a24", "#e03c8a"])));
        let accent = to_hsl(parse(&t["accent"]));
        assert!(hue_diff(accent.h, to_hsl(parse("#e03c8a")).h).abs() < 5.0);
    }

    #[test]
    fn contrast_holds_for_any_colours() {
        // A tiny LCG: no crate for a property test.
        let mut state: u64 = 0x5eed;
        let mut next = || {
            state = state
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            (state >> 33) as u32
        };
        for _ in 0..2000 {
            let n = 1 + next() as usize % 8;
            let list: Vec<String> = (0..n)
                .map(|_| format!("#{:06x}", next() & 0xff_ffff))
                .collect();
            check(&list);
        }
    }

    #[test]
    fn validation() {
        assert!(valid(&seeds(&["#a0b1c2"])));
        assert!(!valid(&[]));
        assert!(!valid(&seeds(&["#A0B1C2"])));
        assert!(!valid(&seeds(&["a0b1c2"])));
        assert!(!valid(&seeds(&["#a0b1c"])));
        assert!(!valid(&seeds(&["#a0b1cg"])));
        assert!(!valid(&vec!["#000000".to_string(); 9]));
    }

    #[test]
    fn installs_over_the_previous_photo_theme_only() {
        let omarchy = std::env::temp_dir().join(format!(
            "omnilink-photo-theme-{}",
            crate::identity::hex(&crate::wire::random::<8>())
        ));
        let other = omarchy.join("themes/mine");
        fs::create_dir_all(&other).unwrap();
        fs::write(other.join("colors.toml"), "x").unwrap();
        let photo = omarchy.join("photo.jpg");
        for (colors, jpeg) in [("first", b"\xff\xd8\xff1"), ("second", b"\xff\xd8\xff2")] {
            fs::write(&photo, jpeg).unwrap();
            install(&omarchy, colors, &photo).unwrap();
        }
        let theme = omarchy.join("themes").join(DIR);
        assert_eq!(
            fs::read_to_string(theme.join("colors.toml")).unwrap(),
            "second"
        );
        assert_eq!(
            fs::read(theme.join("backgrounds/1-photo.jpg")).unwrap(),
            b"\xff\xd8\xff2"
        );
        assert_eq!(fs::read_dir(theme.join("backgrounds")).unwrap().count(), 1);
        assert_eq!(fs::read_to_string(other.join("colors.toml")).unwrap(), "x");
        let mut names: Vec<_> = fs::read_dir(&omarchy)
            .unwrap()
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        names.sort();
        assert_eq!(names, ["photo.jpg", "themes"]);
        fs::remove_dir_all(&omarchy).unwrap();
    }

    #[test]
    fn hsl_round_trips() {
        for hex_in in ["#000000", "#ffffff", "#7aa2f7", "#f7768e", "#1a1b26"] {
            assert_eq!(hex(to_rgb(to_hsl(parse(hex_in)))), hex_in);
        }
    }
}
