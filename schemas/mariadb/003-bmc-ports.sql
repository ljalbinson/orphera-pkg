-- SPDX-License-Identifier: Apache-2.0
--
-- The VirtualBMC port tables (config/bmc-ports/<hypervisor>.yaml) as MariaDB
-- tables, loaded by `orphera db load` like the inventory and the configs. The
-- files in git are the source of truth; these rows are a copy of them. See
-- docs/IRONIC-DESIGN.md, section 5a, and docs/MARIADB.md.
--
-- Run once, after 001-tables.sql, as a user that may create tables:
--   mariadb < 003-bmc-ports.sql
-- Run it before the next `orphera db load --replace`, which deletes from these
-- tables too.
--
-- The keys repeat the rules of the files: a port once per hypervisor, a VM in
-- one table only, and the VM's config names this hypervisor. That a port lies
-- inside its hypervisor's range is checked by orphera db load and
-- orphera validate-schemas (a CHECK cannot look at another table).

USE orphera;

INSERT IGNORE INTO orphera_schema (version) VALUES (2);

-- So that bmc_port can refer to a VM together with its hypervisor.
ALTER TABLE vm_config
  ADD UNIQUE KEY IF NOT EXISTS vm_config_hostname_hypervisor (hostname, hypervisor);

CREATE TABLE IF NOT EXISTS bmc_port_range (
  hypervisor  VARCHAR(63) NOT NULL,
  first_port  SMALLINT UNSIGNED NOT NULL,
  last_port   SMALLINT UNSIGNED NOT NULL,
  updated_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (hypervisor),
  CONSTRAINT bmc_port_range_hypervisor FOREIGN KEY (hypervisor) REFERENCES node (name)
    ON UPDATE RESTRICT ON DELETE RESTRICT,
  CONSTRAINT bmc_port_range_ok CHECK (first_port >= 1024 AND first_port <= last_port)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS bmc_port (
  hypervisor  VARCHAR(63) NOT NULL,
  port        SMALLINT UNSIGNED NOT NULL,
  node        VARCHAR(63) NOT NULL,
  updated_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (hypervisor, port),
  UNIQUE KEY bmc_port_node (node),
  CONSTRAINT bmc_port_in_table FOREIGN KEY (hypervisor) REFERENCES bmc_port_range (hypervisor)
    ON UPDATE RESTRICT ON DELETE RESTRICT,
  CONSTRAINT bmc_port_vm FOREIGN KEY (node, hypervisor) REFERENCES vm_config (hostname, hypervisor)
    ON UPDATE RESTRICT ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
