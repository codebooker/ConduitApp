//! Trailing noise estimates, updated every 80 samples. No future speech is used.
use super::*;
#[derive(Default)]
pub(super) struct Detector {
    bands: Vec<B>,
    opening: Vec<B>,
    levels: Vec<f64>,
    votes: Vec<bool>,
    votes2: Vec<f64>,
    flat: Vec<bool>,
    floors: Vec<f64>,
    age: usize,
    early: f64,
    loud: bool,
    quick: f64,
    hold: usize,
    base: f64,
    medium: f64,
    light: f64,
    latched: bool,
}
fn push<T>(v: &mut Vec<T>, x: T, n: usize) {
    if v.len() == n {
        v.remove(0);
    }
    v.push(x);
}
fn minlevel(v: &[f64], n: usize) -> f64 {
    v.iter().rev().take(n).copied().fold(100., f64::min)
}
fn quant(v: &[B], i: usize, interp: bool) -> f64 {
    let mut tmp = [0.; 100];
    for (row, t) in v.iter().zip(&mut tmp) {
        *t = row[i]
    }
    let p = 0.15 * (v.len() - usize::from(interp)) as f64;
    let (_, a, b) = tmp[..v.len()].select_nth_unstable_by(p as usize, f64::total_cmp);
    if interp && p.fract() != 0. {
        *a + (b.iter().copied().fold(f64::INFINITY, f64::min) - *a) * p.fract()
    } else {
        *a
    }
}
impl Detector {
    pub(super) fn step(&mut self, e: B) -> (B, B, f64) {
        let t = self.age;
        self.age += 1;
        let band = self
            .bands
            .last()
            .map_or(e, |p| arr(|i| 0.53 * p[i] + 0.47 * e[i]));
        push(&mut self.bands, band, 100);
        let floor: B = arr(|i| quant(&self.bands, i, true));
        let noise = floor.map(db);
        let energy = e.map(db);
        let mid = &energy[1..14];
        let level = mean(mid);
        let sd = stddev(mid);
        let nf = mean(&noise[1..14]);
        push(&mut self.flat, sd < 5. && level > 55., 40);
        push(&mut self.floors, nf, 120);
        let count = self.flat.iter().filter(|x| **x).count() as f64;
        let evidence = if t >= 9
            && nf > 65.
            && stddev(&noise[1..14]) < 7.
            && minlevel(&self.floors, 120) > 60.
        {
            clip((count - 3.) / 5.)
        } else {
            0.
        };
        self.base = (self.base * 0.994).max(evidence);
        self.latched |= self.base >= 0.9;
        push(&mut self.levels, level, 130);
        push(
            &mut self.votes,
            sd > 1.75 && sd < 4.6 && level > 50. && level < 65.,
            42,
        );
        let stable = minlevel(&self.levels, 42);
        let count = self.votes.iter().filter(|x| **x).count() as f64;
        let val = if minlevel(&self.levels, 130) > 49. {
            clip((count - 19.) / 5.)
                * clip((minlevel(&self.levels, 130) - 49.) / 1.5)
                * clip((65. - stable) / 3.)
                * (0.48 + (stable - 50.) * 0.032).clamp(0.42, 1.)
        } else {
            0.
        };
        self.medium = (self.medium * 0.999).max(val.min(self.medium + 0.09));
        push(
            &mut self.votes2,
            if t > 0 && sd < 3.6 && sd > 1.85 && level > 51. && level < 64.5 {
                level
            } else {
                100.
            },
            50,
        );
        let quiet = minlevel(&self.levels[usize::from(t < 130)..], 100);
        let votes = self
            .votes2
            .iter()
            .filter(|v| **v < (quiet + 3.5).min(65.))
            .count() as f64;
        let mut small = if quiet > 50. {
            clip((votes - 10.) / 3.)
                * clip((65. - quiet) / 2.)
                * (0.57 + (quiet - 50.) * 0.03).clamp(0., 0.86)
        } else {
            0.
        };
        if t > 0 && t <= 65 {
            self.opening.push(energy);
        }
        if t == 2 || t == 4 {
            let levels: Vec<_> = self.opening.iter().map(|b| mean(&b[1..14])).collect();
            let m = mean(&levels);
            let s = self.opening.iter().map(|b| stddev(&b[1..14])).sum::<f64>() / t as f64;
            if t == 2 {
                self.loud = m > 66. && s < 4. && stddev(&levels) < 2.;
            } else if m > 52. && m < 63. && stddev(&levels) < 0.85 && s < 3.6 {
                self.quick = (0.6 + (m - 54.) * 0.03).clamp(0.5, 0.8);
            }
        }
        if t < 10 {
            small = small.max(self.quick);
        }
        if t == 18 || t == 65 {
            let v: [f64; 11] = arr(|i| quant(&self.opening, i + 4, false));
            if mean(&v) > if t == 18 { 52. } else { 54.5 } && mean(&v) < 61. && stddev(&v) < 1.95 {
                self.hold = t + 6;
            }
        }
        if t < self.hold {
            small = small.max(0.68);
        }
        self.light = (self.light * 0.999).max(small.min(self.light + 0.14));
        let mut active = self.base.max(self.light);
        if !self.latched {
            active = active.max(self.medium);
        }
        if self.loud && t < 12 {
            self.early = (0.65 * clip((6. - sd) / 2.)).max(self.early * 0.75);
            active = active.max(self.early * clip((12 - t) as f64 / 4.));
        }
        (noise, arr(|i| db(band[i] / floor[i])), active)
    }
}
