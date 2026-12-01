-- V1005__allow_no_file_status_for_crown_draft_lists.sql
--
-- Crown DRAFT lists are now published to CaTH like FINAL lists (as the daily list, from the same data).
-- Their status rows are created by the crown publish with no file status, as V1004 allows for FINAL, FIRM
-- and WARN; the PDF step sets it later. This adds DRAFT to the V1004 check. Every other list type still
-- requires a file status.
--
-- POST /api/court-list-publish/publish sends FINAL, DRAFT, FIRM and WARN to the crown publish, so the crown
-- publish is the only writer of rows of these types.

ALTER TABLE court_list_publish_status
    DROP CONSTRAINT ck_file_status_required_for_non_sjp_non_crown;

ALTER TABLE court_list_publish_status
    ADD CONSTRAINT ck_file_status_required_for_non_sjp_non_crown
    CHECK (file_status IS NOT NULL
        OR starts_with(court_list_type, 'SJP_')
        OR court_list_type IN ('FINAL', 'DRAFT', 'FIRM', 'WARN'));
