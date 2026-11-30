//! Fast word-slice delta scanner with configurable gap merging.
//!
//! Produces half-open word ranges `[start, end)` encoded as flat `[start0, end0, start1, end1, ...]`.
//! With `max_gap_words == 0`, this matches `PackedBufferDelta.ranges` (maximal contiguous runs of
//! differing words with zero clean words copied).

/// Computes differing word ranges between `prev` and `curr` of length `len`.
///
/// Adjacent differing runs separated by at most `max_gap_words` equal words are merged.
/// Returns a flat `Vec<u32>` of `[start0, end0, start1, end1, ...]`.
pub fn diff_words(prev: Option<&[u32]>, curr: &[u32], max_gap_words: u32) -> Vec<u32> {
    let len = curr.len();
    if len == 0 {
        return Vec::new();
    }
    let Some(prev) = prev else {
        return vec![0, len as u32];
    };
    debug_assert!(prev.len() >= len);
    let prev = &prev[..len];

    let max_gap = max_gap_words as usize;
    let mut ranges: Vec<u32> = Vec::new();
    let mut i = 0usize;

    while i < len {
        // Fast skip equal words in 8-word chunks.
        while i + 8 <= len && prev[i..i + 8] == curr[i..i + 8] {
            i += 8;
        }
        while i < len && prev[i] == curr[i] {
            i += 1;
        }
        if i >= len {
            break;
        }

        let start = i;
        let mut end = i + 1;
        i += 1;

        loop {
            // Advance through differing words.
            while i < len && prev[i] != curr[i] {
                i += 1;
                end = i;
            }
            if i >= len || max_gap == 0 {
                break;
            }
            // Check if the next differing word is within `max_gap` equal words.
            let scan_limit = (i + max_gap).min(len);
            let mut j = i;
            while j < scan_limit && prev[j] == curr[j] {
                j += 1;
            }
            if j < len && prev[j] != curr[j] {
                // Gap length is `j - i <= max_gap`: merge into the current range.
                i = j + 1;
                end = i;
            } else {
                // Gap exceeds `max_gap` or reached end of buffer.
                i = j;
                break;
            }
        }

        ranges.push(start as u32);
        ranges.push(end as u32);
    }

    ranges
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn diff_words_identical_and_empty() {
        assert!(diff_words(Some(&[]), &[], 0).is_empty());
        assert!(diff_words(None, &[], 0).is_empty());
        let a = vec![42u32; 100];
        assert!(diff_words(Some(&a), &a, 0).is_empty());
        assert!(diff_words(Some(&a), &a, 16).is_empty());
        assert_eq!(diff_words(None, &a, 0), vec![0, 100]);
    }

    #[test]
    fn diff_words_exact_and_gap_merging() {
        let prev = vec![0u32; 32];
        let mut curr = prev.clone();
        curr[2] = 1;
        curr[3] = 2;
        curr[6] = 3; // gap of 2 equal words (indices 4, 5)
        curr[20] = 4; // gap of 13 equal words (indices 7..20)
        curr[31] = 5;

        // max_gap = 0 -> 4 distinct ranges
        assert_eq!(
            diff_words(Some(&prev), &curr, 0),
            vec![2, 4, 6, 7, 20, 21, 31, 32]
        );
        // max_gap = 1 -> gap of 2 not merged
        assert_eq!(
            diff_words(Some(&prev), &curr, 1),
            vec![2, 4, 6, 7, 20, 21, 31, 32]
        );
        // max_gap = 2 -> [2, 4) and [6, 7) merge into [2, 7)
        assert_eq!(
            diff_words(Some(&prev), &curr, 2),
            vec![2, 7, 20, 21, 31, 32]
        );
        // max_gap = 16 -> all merge into [2, 32)
        assert_eq!(diff_words(Some(&prev), &curr, 16), vec![2, 32]);
    }
}
