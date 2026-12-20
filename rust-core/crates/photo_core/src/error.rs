use thiserror::Error;

#[derive(Debug, Error, uniffi::Error)]
pub enum PhotoCoreError {
    #[error("I/O error: {detail}")]
    Io { detail: String },

    #[error("Database error: {detail}")]
    Database { detail: String },

    #[error("Decode error: {detail}")]
    Decode { detail: String },

    #[error("Invalid argument: {detail}")]
    InvalidArgument { detail: String },
}

impl From<std::io::Error> for PhotoCoreError {
    fn from(err: std::io::Error) -> Self {
        Self::Io {
            detail: err.to_string(),
        }
    }
}
