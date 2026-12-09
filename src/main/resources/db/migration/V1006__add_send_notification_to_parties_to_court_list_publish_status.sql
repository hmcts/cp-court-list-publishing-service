-- V1006__add_send_notification_to_parties_to_court_list_publish_status.sql
--
-- A crown list publish (FINAL, DRAFT, FIRM, WARN) records whether the user opted in to the list being sent
-- to the case parties (sendNotificationToParties on POST /api/court-list-publish/publish). Each publish of
-- the list replaces the previous choice. Existing rows and every other list type are false.

ALTER TABLE court_list_publish_status
    ADD COLUMN send_notification_to_parties BOOLEAN NOT NULL DEFAULT FALSE;
