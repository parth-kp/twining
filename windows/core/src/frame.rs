use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize, Default, Debug, Clone, PartialEq)]
#[serde(default)]
pub struct Header {
    pub t: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub v: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ch: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub dir: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub secret: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mime: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub size: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub offset: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sha256: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ok: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub on: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub icon: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub age: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub nonce: Option<String>,
}

impl Header {
    pub fn new(t: &str) -> Self {
        Header { t: t.into(), ..Default::default() }
    }
    pub fn id(t: &str, id: &str) -> Self {
        Header { t: t.into(), id: Some(id.into()), ..Default::default() }
    }
}

#[derive(Debug)]
pub enum WireError {
    BadFrame,
    Closed,
    Timeout,
    Denied,
    Cancelled,
    HashMismatch,
    NotAFile,
    /// The local disk, never the network.
    File(std::io::Error),
}

pub type Result<T> = std::result::Result<T, WireError>;

pub const MAX_HEADER: usize = 65_536;

fn body_limit(t: &str) -> usize {
    match t {
        "clip" => 64 << 20,
        "chunk" => 1 << 20,
        _ => 0,
    }
}

pub fn encode(h: &Header, body: &[u8]) -> Result<Vec<u8>> {
    let mut h = h.clone();
    h.size = (!body.is_empty()).then_some(body.len() as i64);
    let json = serde_json::to_vec(&h).map_err(|_| WireError::BadFrame)?;
    if json.len() > MAX_HEADER || body.len() > body_limit(&h.t) {
        return Err(WireError::BadFrame);
    }
    let mut out = Vec::with_capacity(4 + json.len() + body.len());
    out.extend((json.len() as u32).to_be_bytes());
    out.extend(json);
    out.extend(body);
    Ok(out)
}

pub fn header_length(b: [u8; 4]) -> Result<usize> {
    match u32::from_be_bytes(b) as usize {
        n if (1..=MAX_HEADER).contains(&n) => Ok(n),
        _ => Err(WireError::BadFrame),
    }
}

/// The header and the length of the body that follows it.
pub fn decode(json: &[u8]) -> Result<(Header, usize)> {
    let h: Header = serde_json::from_slice(json).map_err(|_| WireError::BadFrame)?;
    let n = usize::try_from(h.size.unwrap_or(0)).map_err(|_| WireError::BadFrame)?;
    if h.t.is_empty() || n > body_limit(&h.t) {
        return Err(WireError::BadFrame);
    }
    Ok((h, n))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let bytes = encode(&Header::id("clip", "x"), b"hello").unwrap();
        let n = header_length(bytes[..4].try_into().unwrap()).unwrap();
        let (h, size) = decode(&bytes[4..4 + n]).unwrap();
        assert_eq!((h.t.as_str(), h.id.as_deref(), size), ("clip", Some("x"), 5));
        assert_eq!(&bytes[4 + n..], b"hello");
    }

    #[test]
    fn limits() {
        assert!(header_length([0; 4]).is_err());
        assert!(header_length([0, 1, 0, 1]).is_err());
        assert!(header_length([0, 1, 0, 0]).is_ok());
        assert!(encode(&Header::new("ping"), b"x").is_err());
        assert!(encode(&Header::new("chunk"), &vec![0; (1 << 20) + 1]).is_err());
        for bad in [r#"{"t":"chunk","size":-1}"#, r#"{"t":"chunk","size":1048577}"#, r#"{"t":"hello","size":1}"#, "{}", "nope"] {
            assert!(decode(bad.as_bytes()).is_err(), "{bad}");
        }
        assert!(decode(br#"{"t":"later","unknown":[1]}"#).is_ok());
    }
}
