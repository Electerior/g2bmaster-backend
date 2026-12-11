-- Browse and facet queries can read dates, status and dimensions without fetching large bodies.
ALTER TABLE bid_notice
  ADD INDEX ix_bid_notice_browse_facets
    (created_date DESC, id ASC, source, state, category, business_division, region, close_date),
  ALGORITHM=INPLACE, LOCK=NONE;
