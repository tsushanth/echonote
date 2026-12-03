package com.kreativekoala.echonote.service

import com.kreativekoala.ratingkit.RatingPolicy

/**
 * ClearVoice-only RatingKit gates. The portfolio default is 2 moments and 2 days since first open, but this app
 * loses many installs before day 2 (about 111 uninstalls against 161 installs a month), so it asks after the first
 * finished transcript.
 *
 * Experiment started 2026-12-03, ClearVoice only: no day gate, so the first transcript on install day can be asked
 * about (it was 1 day before). Read after four weeks from the rating_* events and Play ratings; asking this early may
 * also bring more low ratings. To end it, set minDaysSinceFirstOpen back to 1.
 *
 * Everything else stays at the shared defaults: at most 3 asks, 60 then 120 days apart, quiet after an error, and an
 * ask Google did not show does not use up an attempt. To go back to the shared defaults, call RatingKit.init without a
 * config.
 */
val CLEARVOICE_RATING_CONFIG = RatingPolicy.Config(
    minMoments = 1,
    minDaysSinceFirstOpen = 0,
)
