//! Causal guard for pitch and spectral changes. No stream or speaker labels.

#[derive(Default)]
pub(super) struct Gate {
    pub id: u8,
    pub stats: [f64; 6],
    peak: f64,
    recent: f64,
    count: usize,
    energy: f64,
}

impl Gate {
    pub fn update(
        &mut self,
        x: &[f64; 480],
        prior: Option<f64>,
        pitch: Option<f64>,
        strength: f64,
    ) -> (bool, bool) {
        let rms = (x[160..320].iter().map(|v| v * v).sum::<f64>() / 160.).sqrt();
        self.peak = rms.max(self.peak * 0.975);
        let voiced = pitch.is_some() && rms > self.peak.max(300.) * 0.06;
        // Use fractional-period interpolation because rounding the lag alone
        // can mistake high-frequency voiced harmonics for noise.
        let r = if let Some(hz) = pitch {
            let lag = 8000. / hz;
            let l = lag.floor() as usize;
            let mut xx = 1.;
            let mut yy = 1.;
            let mut xy = 0.;
            for i in 160 - l / 2..320 - l / 2 {
                let a = x[i];
                let b = x[i + l] + lag.fract() * (x[i + l + 1] - x[i + l]);
                xx += a * a;
                yy += b * b;
                xy += a * b;
            }
            xy / (xx * yy).sqrt()
        } else {
            0.
        };
        if voiced {
            self.count = (self.count + 1).min(12);
            self.recent += (r - self.recent) / self.count as f64;
        } else if rms < 10. {
            self.count = self.count.saturating_sub(1);
        }
        let movement = pitch.zip(prior).map_or(0., |(a, b)| (a / b).log2().abs());
        let level = ((rms + 16.) / (self.energy + 16.)).log2().abs();
        self.energy = rms;
        self.stats = [rms, pitch.unwrap_or(0.), strength, r, self.recent, movement];
        let transition = voiced && prior.is_some() && (movement > 0.055 || level > 0.65);
        let mixed = voiced && (0.55..0.92).contains(&r);
        let irregular = self.count >= 5 && self.recent < 0.87;
        match self.id {
            1 => (mixed, mixed),
            2 => (irregular, irregular),
            3 => (mixed && !transition, mixed && !transition),
            4 => (mixed && !transition, irregular && !transition),
            5 => (
                voiced && r >= 0.90 && !transition,
                voiced && r >= 0.90 && !transition,
            ),
            _ => (false, false),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn periodic_regimes() {
        let x = std::array::from_fn(|j| 1200. * (j as f64 * std::f64::consts::TAU / 64.).cos());
        for id in 1..=5 {
            let mut gate = Gate {
                id,
                ..Default::default()
            };
            for _ in 0..15 {
                gate.update(&x, Some(125.), Some(125.), 1.);
            }
            assert_eq!(
                gate.update(&x, Some(125.), Some(125.), 1.),
                (id == 5, id == 5)
            );
            assert_eq!(gate.update(&[0.; 480], None, None, 0.), (false, false));
        }
    }
}
