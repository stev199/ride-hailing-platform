-- V13 (P8-5c): pickup PIN. Generated at driver-accept (6 digits, crypto-random),
-- shown ONLY to the rider, presented BY THE DRIVER at trip start (start refuses
-- without a matching pin) - the driver cannot begin the trip without the
-- passenger present. pin_verified_at stamps the verified start.

ALTER TABLE rides ADD COLUMN pickup_pin TEXT;
ALTER TABLE rides ADD COLUMN pin_verified_at TIMESTAMPTZ;
