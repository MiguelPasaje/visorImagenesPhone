use std::path::Path;
use redb::{Database, ReadableDatabase, ReadableTable, TableDefinition};

use crate::error::PhotoCoreError;
use crate::models::{PhotoEntry, UserPrefs};

const INDEX_TABLE: TableDefinition<&str, &[u8]> = TableDefinition::new("photo_index");
const PREFS_TABLE: TableDefinition<&str, &[u8]> = TableDefinition::new("user_prefs");
const SNAPSHOT_KEY: &str = "sorted_photos_v2";
const PREFS_KEY: &str = "prefs_v1";

pub struct PersistentIndex {
    db: Database,
}

impl PersistentIndex {
    pub fn open(db_path: &Path) -> Result<Self, PhotoCoreError> {
        let db = Database::create(db_path).map_err(|e| PhotoCoreError::Database {
            detail: format!("Failed to open redb at {}: {e}", db_path.display()),
        })?;

        let write_txn = db.begin_write().map_err(db_err)?;
        {
            let _ = write_txn.open_table(INDEX_TABLE).map_err(db_err)?;
            let _ = write_txn.open_table(PREFS_TABLE).map_err(db_err)?;
        }
        write_txn.commit().map_err(db_err)?;

        Ok(Self { db })
    }

    pub fn load_all(&self) -> Result<Vec<PhotoEntry>, PhotoCoreError> {
        let read_txn = self.db.begin_read().map_err(db_err)?;
        let table = read_txn.open_table(INDEX_TABLE).map_err(db_err)?;
        let Some(value) = table.get(SNAPSHOT_KEY).map_err(db_err)? else {
            return Ok(Vec::new());
        };
        let entries: Vec<PhotoEntry> =
            bincode::deserialize(value.value()).map_err(|e| PhotoCoreError::Database {
                detail: format!("Failed to deserialize photo index: {e}"),
            })?;
        Ok(entries)
    }

    pub fn save_all(&self, entries: &[PhotoEntry]) -> Result<(), PhotoCoreError> {
        let encoded = bincode::serialize(entries).map_err(|e| PhotoCoreError::Database {
            detail: format!("Failed to serialize photo index: {e}"),
        })?;
        let write_txn = self.db.begin_write().map_err(db_err)?;
        {
            let mut table = write_txn.open_table(INDEX_TABLE).map_err(db_err)?;
            table.insert(SNAPSHOT_KEY, encoded.as_slice()).map_err(db_err)?;
        }
        write_txn.commit().map_err(db_err)?;
        Ok(())
    }

    pub fn load_prefs(&self) -> Result<UserPrefs, PhotoCoreError> {
        let read_txn = self.db.begin_read().map_err(db_err)?;
        let table = read_txn.open_table(PREFS_TABLE).map_err(db_err)?;
        let Some(value) = table.get(PREFS_KEY).map_err(db_err)? else {
            return Ok(UserPrefs::default());
        };
        let prefs: UserPrefs =
            bincode::deserialize(value.value()).map_err(|e| PhotoCoreError::Database {
                detail: format!("Failed to deserialize prefs: {e}"),
            })?;
        Ok(prefs)
    }

    pub fn save_prefs(&self, prefs: &UserPrefs) -> Result<(), PhotoCoreError> {
        let encoded = bincode::serialize(prefs).map_err(|e| PhotoCoreError::Database {
            detail: format!("Failed to serialize prefs: {e}"),
        })?;
        let write_txn = self.db.begin_write().map_err(db_err)?;
        {
            let mut table = write_txn.open_table(PREFS_TABLE).map_err(db_err)?;
            table.insert(PREFS_KEY, encoded.as_slice()).map_err(db_err)?;
        }
        write_txn.commit().map_err(db_err)?;
        Ok(())
    }
}

pub fn sort_entries_desc(entries: &mut [PhotoEntry]) {
    entries.sort_unstable_by(|a, b| {
        b.date_taken_ms
            .cmp(&a.date_taken_ms)
            .then_with(|| b.date_modified_sec.cmp(&a.date_modified_sec))
            .then_with(|| b.id.cmp(&a.id))
    });
}

fn db_err(err: impl std::fmt::Display) -> PhotoCoreError {
    PhotoCoreError::Database {
        detail: err.to_string(),
    }
}
