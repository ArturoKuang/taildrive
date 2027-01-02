mod api;
mod auth;
mod capacity;
pub mod config;
mod content;
mod db;
mod drive;
pub mod error;
mod media_ticket;
mod precondition;
pub mod reader;
pub mod storage;
mod stream_cache;
mod stream_engine;
mod sync_mode;
mod tailnet_login;
mod thumbnails;
mod tree;
mod upload_body;

use std::{
    future::{Future, IntoFuture},
    net::SocketAddr,
    sync::Arc,
    time::Duration,
};

use axum::{
    extract::Request,
    http::{HeaderValue, header},
    middleware::{self, Next},
    response::Response,
    serve::ListenerExt,
};
use config::Config;
use db::StartupResult;
use drive::Drive;
use storage::StorageBackend;
use taildrive_core::hash::sha256_hex;
use tokio::{net::TcpListener, sync::oneshot, time::sleep};
use tower_http::{services::ServeDir, timeout::RequestBodyTimeoutLayer};

#[derive(Clone)]
pub struct App {
    state: Arc<AppState>,
}

struct AppState {
    drive: Arc<Drive>,
    token_hashes: Vec<String>,
    node: String,
    web_dir: Option<std::path::PathBuf>,
    releases_dir: Option<std::path::PathBuf>,
    reader: Arc<reader::Reader>,
    thumbnails: Arc<thumbnails::ThumbnailService>,
    stream_signer: auth::StreamSigner,
    login_policy: tailnet_login::LoginPolicy,
    body_idle_timeout: Duration,
    shutdown_grace: Duration,
    discards: upload_body::Discards,
}

impl App {
    pub async fn new(config: Config) -> StartupResult<Self> {
        let storage = config.build_storage().await?;
        Self::with_storage(config, storage).await
    }

    pub async fn with_storage(
        config: Config,
        storage: Arc<dyn StorageBackend>,
    ) -> StartupResult<Self> {
        // Acquire the data directory lock before either store performs recovery.
        let drive = Drive::new(&config, storage.clone()).await?;
        let reader = reader::Reader::open(&config, storage, drive.reservations.clone()).await?;
        let thumbnails = Arc::new(thumbnails::ThumbnailService::new(&config.data_dir));
        let login_policy = tailnet_login::LoginPolicy::new(&config.reader_public_url);
        Ok(Self {
            state: Arc::new(AppState {
                drive,
                token_hashes: config
                    .api_tokens
                    .iter()
                    .filter(|token| !token.is_empty())
                    .map(sha256_hex)
                    .collect(),
                node: config.node_name,
                web_dir: config.web_dir,
                releases_dir: config.releases_dir,
                reader,
                thumbnails,
                stream_signer: auth::StreamSigner::new_ephemeral(),
                login_policy,
                body_idle_timeout: config.body_idle_timeout,
                shutdown_grace: config.shutdown_grace,
                discards: upload_body::Discards::new(),
            }),
        })
    }

    pub fn router(&self) -> axum::Router {
        // An upload holds locks and reservations while its body arrives. A client that vanished
        // without closing its connection must not keep them.
        let router = api::router(self.clone())
            .layer(RequestBodyTimeoutLayer::new(self.state.body_idle_timeout));
        let router = match &self.state.web_dir {
            Some(dir) => {
                let static_router = axum::Router::new()
                    .fallback_service(ServeDir::new(dir))
                    .layer(middleware::from_fn(static_cache_headers));
                router.fallback_service(static_router)
            }
            None => router,
        };
        // Outside everything else, so that no route can be added without it.
        router
            .layer(middleware::from_fn_with_state(
                self.clone(),
                tailnet_login::screen,
            ))
            .layer(middleware::map_response(embedding_headers))
    }

    pub async fn serve(
        &self,
        listener: TcpListener,
        shutdown: impl Future<Output = ()> + Send + 'static,
    ) -> std::io::Result<()> {
        let listener = listener.tap_io(|tcp| {
            let _ = tcp.set_nodelay(true);
        });
        let (stopping, stopped) = oneshot::channel();
        let discards = self.state.discards.clone();
        let server = axum::serve(
            listener,
            self.router()
                .into_make_service_with_connect_info::<SocketAddr>(),
        )
        .with_graceful_shutdown(async move {
            shutdown.await;
            let _ = stopping.send(());
            discards.stop();
        })
        .into_future();
        let grace = self.state.shutdown_grace;
        // A client that stopped reading would otherwise keep the server from ever exiting.
        let deadline = async {
            tokio::select! {
                _ = stopped => {}
                () = self.state.drive.maintain() => {}
            }
            sleep(grace).await;
        };
        let result = tokio::select! {
            result = server => result,
            () = deadline => {
                tracing::warn!(?grace, "closing connections that outlived the shutdown grace period");
                Ok(())
            }
        };
        self.state.drive.drain().await;
        result
    }
}

async fn embedding_headers(mut response: Response) -> Response {
    let shared = response.extensions().get::<content::SharedFile>().is_some();
    let headers = response.headers_mut();
    if shared {
        headers.insert(
            "cross-origin-resource-policy",
            HeaderValue::from_static("cross-origin"),
        );
    } else {
        headers.insert(
            "cross-origin-resource-policy",
            HeaderValue::from_static("same-origin"),
        );
        headers.append(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static("frame-ancestors 'self'"),
        );
        headers.insert(
            header::X_FRAME_OPTIONS,
            HeaderValue::from_static("SAMEORIGIN"),
        );
    }
    response
}

async fn static_cache_headers(request: Request, next: Next) -> Response {
    let immutable = request.uri().path().starts_with("/assets/");
    let mut response = next.run(request).await;
    let headers = response.headers_mut();
    if immutable {
        headers.insert(
            header::CACHE_CONTROL,
            HeaderValue::from_static("public, max-age=31536000, immutable"),
        );
    } else {
        headers.insert(
            header::CACHE_CONTROL,
            HeaderValue::from_static("no-cache, no-store, must-revalidate"),
        );
        headers.insert(header::PRAGMA, HeaderValue::from_static("no-cache"));
    }
    response
}
