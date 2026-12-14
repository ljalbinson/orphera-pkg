-- SPDX-License-Identifier: Apache-2.0
--
-- How a VM is built (docs/IRONIC-DESIGN.md): the column vm_config.provisioning,
-- a JSON object with the config's provisioned, boot_mode, pxe, bmc and
-- root_device, and nic0's mac as nic0_mac; NULL for a VM that has none of them.
-- 001-tables.sql has it for a new database; this adds it to an existing one.
-- Safe to run again. Run it before the next `orphera db load --replace`, which
-- writes the column.
--   mariadb < 004-provisioning.sql

USE orphera;

INSERT IGNORE INTO orphera_schema (version) VALUES (3);

ALTER TABLE vm_config
  ADD COLUMN IF NOT EXISTS provisioning LONGTEXT NULL AFTER extensions;
ALTER TABLE vm_config
  ADD CONSTRAINT IF NOT EXISTS vm_config_provisioning_ok
    CHECK (provisioning IS NULL OR JSON_VALID(provisioning));
