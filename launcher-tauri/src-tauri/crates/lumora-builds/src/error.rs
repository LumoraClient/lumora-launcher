//! What can go wrong. The launcher turns each case into a text from its language files.

use std::fmt;

#[derive(Debug)]
pub enum Error {
    /// The release server or a file could not be reached.
    Network(String),
    /// The server answered with an unexpected status.
    Http(u16),
    /// The server refused: the account may not use this channel.
    NotAllowed,
    /// There is no session of this account (any more).
    NotSignedIn,
    /// The server refused a request about the own account and says why. `retry_after`: seconds.
    Refused { code: String, args: Vec<String>, retry_after: Option<u64> },
    /// The server does not know this build or file.
    NotFound,
    /// The manifest is not signed by a key this launcher trusts for the channel.
    Signature,
    /// The manifest is signed but not acceptable (schema, paths, sizes ...).
    Manifest(String),
    /// The build needs a newer launcher (the required version).
    LauncherTooOld(String),
    /// A published build must never change, but its manifest differs from the installed one.
    Changed(String),
    /// A file does not have the expected SHA-256.
    Checksum(String),
    /// The build is not (completely) installed.
    NotInstalled(String),
    /// The build was blocked and must not start.
    Blocked(String),
    /// The build is active, protected or used and therefore stays.
    Kept(String),
    /// The Lumora settings were written by a build with a newer data format: the player has to choose.
    DataNewer { have: u32, need: u32 },
    /// There is no backup of the settings in a format this build reads.
    NoBackup,
    Cancelled,
    Io(std::io::Error),
}

pub type Result<T> = std::result::Result<T, Error>;

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Network(e) => write!(f, "network: {e}"),
            Error::Http(s) => write!(f, "release server: HTTP {s}"),
            Error::NotAllowed => write!(f, "not allowed for this account"),
            Error::NotSignedIn => write!(f, "not signed in at the release server"),
            Error::Refused { code, .. } => write!(f, "refused: {code}"),
            Error::NotFound => write!(f, "not found on the release server"),
            Error::Signature => write!(f, "manifest signature is not valid"),
            Error::Manifest(e) => write!(f, "manifest: {e}"),
            Error::LauncherTooOld(v) => write!(f, "needs launcher {v} or newer"),
            Error::Changed(b) => write!(f, "manifest of the published build {b} changed"),
            Error::Checksum(p) => write!(f, "checksum mismatch: {p}"),
            Error::NotInstalled(b) => write!(f, "build {b} is not completely installed"),
            Error::Blocked(b) => write!(f, "build {b} is blocked"),
            Error::Kept(b) => write!(f, "build {b} is in use or protected"),
            Error::DataNewer { have, need } => write!(f, "settings have data format {have}, the build reads {need}"),
            Error::NoBackup => write!(f, "no backup in a readable data format"),
            Error::Cancelled => write!(f, "cancelled"),
            Error::Io(e) => write!(f, "{e}"),
        }
    }
}

impl Error {
    /// An answer that is not what it should be. What it contains stays out of the text: it may be a token.
    pub(crate) fn unreadable(e: serde_json::Error) -> Self {
        Error::Network(format!("unreadable answer ({:?}, line {}, column {})", e.classify(), e.line(), e.column()))
    }
}

impl std::error::Error for Error {}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Error::Io(e)
    }
}

impl From<reqwest::Error> for Error {
    fn from(e: reqwest::Error) -> Self {
        // without the URL: nothing about the request belongs into a log
        Error::Network(e.without_url().to_string())
    }
}
