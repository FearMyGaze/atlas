use std::sync::Arc;

use crate::access::AccessLogger;
use crate::auth::AuthClient;
use crate::config::Config;
use crate::crypto::Crypter;
use crate::processor::Processor;
use crate::ratelimit::Limiter;
use crate::storage::Storage;

/// Shared application state for all API handlers.
pub struct AppState {
    pub cfg: Arc<Config>,
    pub auth: Arc<AuthClient>,
    pub store: Storage,
    pub crypter: Arc<Crypter>,
    pub proc: Arc<Processor>,
    pub limiter: Arc<Limiter>,
    pub auth_limiter: Arc<Limiter>,
    pub access: AccessLogger,
}
