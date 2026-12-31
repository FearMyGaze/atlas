//! Atlas encrypted file storage backend.
//!
//! The library crate exposes the server modules so `main.rs` stays a thin
//! entry point and integration tests can exercise the public API.

pub mod access;
pub mod auth;
pub mod config;
pub mod crypto;
pub mod extractors;
pub mod handlers;
pub mod http;
pub mod i18n;
pub mod middleware;
pub mod processor;
pub mod ratelimit;
pub mod routes;
pub mod state;
pub mod storage;
pub mod time;
pub mod types;
pub mod validation;
