-- An approved device link stays until it expires, with the session its first poll opened (DeviceLinks.poll): a device whose
-- answer was lost polls again and gets that session's tokens anew. The link goes with its session, so a device signed
-- out meanwhile can't come back through it.
ALTER TABLE device_links ADD COLUMN session_id uuid REFERENCES sessions (id) ON DELETE CASCADE;
