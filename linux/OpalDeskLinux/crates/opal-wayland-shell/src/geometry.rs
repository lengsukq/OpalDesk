//! Logical-size sharing and `xdg_toplevel` size-bound decisions (pure).
//!
//! Two small concerns live here so they stay unit-testable without a
//! compositor (same pattern as [`crate::queue`] / [`crate::debounce`]):
//!
//! - [`LogicalSizeCell`] — the committed logical (surface-local) window size
//!   shared between the shell pump thread (writer, on every applied
//!   geometry) and [`crate::WindowHandle`] clones (readers). This is what
//!   backs `WindowHandle::current_logical_size()`, giving the integration
//!   layer the REAL window size instead of a seeded default.
//! - [`normalize_bounds`] / [`should_apply_bounds`] — legality and
//!   dedup decisions for `xdg_toplevel.set_min_size` / `set_max_size`
//!   pairs, backing `WindowHandle::set_size_bounds`.

use std::sync::Mutex;

/// Minimum and maximum logical (surface-local) window size:
/// `((min_w, min_h), (max_w, max_h))`. An outer `None` (where the type is
/// optional) means "no bounds".
pub type SizeBounds = ((u32, u32), (u32, u32));

/// Shared, thread-safe cell holding a window's committed logical size.
///
/// The shell pump thread writes on every applied geometry change (window
/// creation seeds it with `WindowConfig.initial_logical_size`); any
/// [`crate::WindowHandle`] clone may read at any time.
#[derive(Debug)]
pub struct LogicalSizeCell {
    size: Mutex<(u32, u32)>,
}

impl LogicalSizeCell {
    /// Create the cell seeded with `size`.
    pub fn new(size: (u32, u32)) -> Self {
        LogicalSizeCell {
            size: Mutex::new(size),
        }
    }

    /// Current committed logical (surface-local) size snapshot.
    pub fn get(&self) -> (u32, u32) {
        *self
            .size
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    /// Record a newly committed logical size.
    pub fn set(&self, size: (u32, u32)) {
        *self
            .size
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = size;
    }
}

/// Validates and repairs a toplevel size-bounds pair before it reaches the
/// protocol layer.
///
/// Rules (documented, deterministic):
/// - `None` clears the bounds and is returned unchanged.
/// - Any zero dimension clears the bounds (`None`): `xdg_toplevel` uses
///   0 as "unset", so a partially-specified bound cannot be expressed and
///   the safe answer is to drop the whole pair.
/// - Per axis, the max is raised to the min when `min > max` (an illegal
///   pair would make some compositors reject both; clamping keeps the
///   requested minimum, which is the stronger guarantee for aspect snap).
///   The min is never lowered.
pub fn normalize_bounds(bounds: Option<SizeBounds>) -> Option<SizeBounds> {
    let ((min_w, min_h), (max_w, max_h)) = bounds?;
    if min_w == 0 || min_h == 0 || max_w == 0 || max_h == 0 {
        return None;
    }
    Some(((min_w, min_h), (max_w.max(min_w), max_h.max(min_h))))
}

/// Whether a bounds update must be applied given the previously applied
/// value. `next` is compared after normalization semantics: identical
/// pairs are skipped so repeated profile decisions do not spam
/// `set_min_size` / `set_max_size` round-trips.
pub fn should_apply_bounds(current: Option<SizeBounds>, next: Option<SizeBounds>) -> bool {
    current != next
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn logical_size_cell_roundtrip_and_sharing() {
        let cell = std::sync::Arc::new(LogicalSizeCell::new((1280, 720)));
        assert_eq!(cell.get(), (1280, 720));
        // A clone of the Arc (what WindowHandle holds) must observe writes
        // done through the original (the pump-thread write path).
        let shared = std::sync::Arc::clone(&cell);
        cell.set((432, 768));
        assert_eq!(shared.get(), (432, 768));
        cell.set((1, 1));
        assert_eq!(cell.get(), (1, 1));
    }

    #[test]
    fn normalize_bounds_passes_legal_pairs() {
        let pair = ((300, 600), (1200, 1920));
        assert_eq!(normalize_bounds(Some(pair)), Some(pair));
        assert_eq!(
            normalize_bounds(Some(((1, 1), (1, 1)))),
            Some(((1, 1), (1, 1)))
        );
        assert_eq!(normalize_bounds(None), None);
    }

    #[test]
    fn normalize_bounds_clears_zero_dimensions() {
        // Any zero in the pair means "unset" on the wire; the whole pair is
        // dropped instead of expressing a half-bounded window.
        assert_eq!(normalize_bounds(Some(((0, 600), (1200, 1920)))), None);
        assert_eq!(normalize_bounds(Some(((300, 600), (1200, 0)))), None);
    }

    #[test]
    fn normalize_bounds_raises_max_to_min() {
        // min > max is illegal; the requested minimum wins (aspect snap
        // relies on the minimum being honored).
        assert_eq!(
            normalize_bounds(Some(((800, 1400), (432, 768)))),
            Some(((800, 1400), (800, 1400)))
        );
        // Mixed axes: only the offending axis is repaired.
        assert_eq!(
            normalize_bounds(Some(((432, 200), (500, 100)))),
            Some(((432, 200), (500, 200)))
        );
    }

    #[test]
    fn bounds_dedup_skips_identical_updates() {
        let a = Some(((432, 768), (432, 768)));
        assert!(!should_apply_bounds(a, a), "identical bounds must dedup");
        assert!(should_apply_bounds(None, a), "setting from clear applies");
        assert!(should_apply_bounds(a, None), "clearing from set applies");
        let b = Some(((920, 690), (920, 690)));
        assert!(should_apply_bounds(a, b), "changed bounds apply");
        // None == None dedups too (repeated no-op decisions).
        assert!(!should_apply_bounds(None, None));
    }
}
