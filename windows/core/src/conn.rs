use crate::frame::{decode, encode, header_length, Header, Result, WireError};
use std::{sync::Arc, time::{Duration, SystemTime, UNIX_EPOCH}};
use tokio::io::{split, AsyncReadExt, AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::{net::TcpStream, sync::Mutex, time::timeout};
use tokio_rustls::TlsStream;
use tokio_util::sync::CancellationToken;

/// Milliseconds since 1970. Unlike `Instant`, it keeps counting during sleep everywhere.
pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as i64)
}

pub struct Frame {
    pub header: Header,
    /// When the header arrived, which can be long before a large body has.
    pub at: i64,
    pub body: Vec<u8>,
}

pub struct FrameConn {
    r: Mutex<ReadHalf<TlsStream<TcpStream>>>,
    w: Mutex<WriteHalf<TlsStream<TcpStream>>>,
    closed: CancellationToken,
}

impl FrameConn {
    pub fn new(s: TlsStream<TcpStream>) -> Arc<Self> {
        let (r, w) = split(s);
        Arc::new(FrameConn { r: Mutex::new(r), w: Mutex::new(w), closed: CancellationToken::new() })
    }

    pub async fn send(&self, h: &Header, body: &[u8]) -> Result<()> {
        self.send_now(body, || Ok(h.clone())).await
    }

    /// Asks for the header only once it is this frame's turn, so an age or a pause can't go stale in the queue.
    pub async fn send_now(&self, body: &[u8], header: impl FnOnce() -> Result<Header>) -> Result<()> {
        let write = async {
            let mut w = self.w.lock().await;
            let data = encode(&header()?, body)?;
            w.write_all(&data).await.map_err(|_| WireError::Closed)?;
            w.flush().await.map_err(|_| WireError::Closed)
        };
        tokio::select! {
            r = write => r,
            _ = self.closed.cancelled() => Err(WireError::Closed),
        }
    }

    /// Dropping this halfway loses the frame, so only do that when the connection is over.
    pub async fn next(&self) -> Result<Frame> {
        let read = async {
            let mut r = self.r.lock().await;
            let mut n = [0; 4];
            r.read_exact(&mut n).await.map_err(|_| WireError::Closed)?;
            let mut json = vec![0; header_length(n)?];
            r.read_exact(&mut json).await.map_err(|_| WireError::Closed)?;
            let at = now_ms();
            let (header, size) = decode(&json)?;
            let mut body = vec![0; size];
            r.read_exact(&mut body).await.map_err(|_| WireError::Closed)?;
            Ok(Frame { header, at, body })
        };
        tokio::select! {
            r = read => r,
            _ = self.closed.cancelled() => Err(WireError::Closed),
        }
    }

    pub fn close(&self) {
        self.closed.cancel();
    }

    pub async fn finish(&self) {
        let _ = timeout(Duration::from_secs(1), async { self.w.lock().await.shutdown().await }).await;
        self.close();
    }
}
