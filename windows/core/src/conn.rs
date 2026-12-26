use crate::frame::{decode, encode, header_length, Header, Result, WireError};
use std::{sync::Arc, time::Duration};
use tokio::io::{split, AsyncReadExt, AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::{net::TcpStream, sync::Mutex, time::timeout};
use tokio_rustls::server::TlsStream;
use tokio_util::sync::CancellationToken;

pub struct Frame {
    pub header: Header,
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
        let data = encode(h, body)?;
        let write = async {
            let mut w = self.w.lock().await;
            w.write_all(&data).await?;
            w.flush().await
        };
        tokio::select! {
            r = write => r.map_err(|_| WireError::Closed),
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
            let (header, size) = decode(&json)?;
            let mut body = vec![0; size];
            r.read_exact(&mut body).await.map_err(|_| WireError::Closed)?;
            Ok(Frame { header, body })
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
