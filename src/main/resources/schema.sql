-- QR Event System schema, version 2 (multi-event).
-- Fresh databases are created with this file. Existing version 0 databases are
-- upgraded in place by com.qrevent.db.Database#migrateIfNeeded after a verified backup.

CREATE TABLE events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  description TEXT NOT NULL DEFAULT '',
  start_datetime TEXT,
  end_datetime TEXT,
  location TEXT NOT NULL DEFAULT '',
  image_path TEXT,
  ticket_price REAL NOT NULL DEFAULT 0 CHECK (ticket_price >= 0),
  currency TEXT NOT NULL DEFAULT 'EGP',
  max_capacity INTEGER NOT NULL CHECK (max_capacity >= 0),
  registration_deadline TEXT,
  registration_opens TEXT,
  payment_required INTEGER NOT NULL DEFAULT 0 CHECK (payment_required IN (0, 1)),
  payment_instructions TEXT NOT NULL DEFAULT '',
  vodafone_cash TEXT NOT NULL DEFAULT '',
  instapay TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'PUBLISHED', 'CLOSED', 'CANCELLED')),
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE registrations (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  event_id INTEGER NOT NULL REFERENCES events(id),
  name TEXT NOT NULL,
  phone TEXT NOT NULL,
  email TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'accepted', 'rejected')),
  payment_file TEXT NOT NULL DEFAULT '',
  note TEXT,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  decided_at TIMESTAMP
);

CREATE TABLE volunteers (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  token TEXT NOT NULL UNIQUE,
  active INTEGER NOT NULL DEFAULT 1,
  last_seen TIMESTAMP,
  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE attendees (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  event_id INTEGER NOT NULL REFERENCES events(id),
  reg_id INTEGER NOT NULL REFERENCES registrations(id),
  name TEXT NOT NULL,
  email TEXT NOT NULL,
  is_leader INTEGER NOT NULL DEFAULT 0,
  token TEXT NOT NULL UNIQUE,
  email_sent INTEGER NOT NULL DEFAULT 0,
  used INTEGER NOT NULL DEFAULT 0,
  used_at TIMESTAMP,
  scanned_by INTEGER REFERENCES volunteers(id)
);

CREATE TABLE volunteer_events (
  volunteer_id INTEGER NOT NULL REFERENCES volunteers(id) ON DELETE CASCADE,
  event_id INTEGER NOT NULL REFERENCES events(id) ON DELETE CASCADE,
  assigned_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (volunteer_id, event_id)
);

CREATE TABLE settings (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);

CREATE INDEX idx_events_status ON events(status);
CREATE INDEX idx_reg_event_status ON registrations(event_id, status);
CREATE INDEX idx_reg_status ON registrations(status);
CREATE INDEX idx_reg_email ON registrations(email);
CREATE INDEX idx_att_token ON attendees(token);
CREATE INDEX idx_att_reg_id ON attendees(reg_id);
CREATE INDEX idx_att_used ON attendees(used);
CREATE INDEX idx_att_event ON attendees(event_id);
CREATE INDEX idx_att_event_used ON attendees(event_id, used);
CREATE INDEX idx_vol_token ON volunteers(token);
CREATE INDEX idx_vevent_event ON volunteer_events(event_id);

PRAGMA user_version = 2;
