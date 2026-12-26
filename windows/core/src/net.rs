use crate::{gate::Gate, identity::{sha256_hex, Identity}};
use mdns_sd::{IfKind, ServiceDaemon, ServiceInfo};
use rustls::client::{danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier}, Resumption};
use rustls::crypto::{ring, verify_tls13_signature, CryptoProvider};
use rustls::pki_types::{CertificateDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::server::{danger::{ClientCertVerified, ClientCertVerifier}, NoServerSessionStorage};
use rustls::{CertificateError, ClientConfig, DigitallySignedStruct, DistinguishedName, Error, ServerConfig, SignatureScheme};
use std::{net::{Ipv4Addr, UdpSocket}, sync::Arc, time::Instant};

#[derive(Debug)]
struct Pinned {
    gate: Arc<Gate>,
    provider: Arc<CryptoProvider>,
}

impl ClientCertVerifier for Pinned {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn verify_client_cert(&self, leaf: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: UnixTime) -> Result<ClientCertVerified, Error> {
        if self.gate.may_handshake(&sha256_hex(leaf), Instant::now()) {
            Ok(ClientCertVerified::assertion())
        } else {
            Err(Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure))
        }
    }

    fn verify_tls12_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.3 only".into()))
    }

    /// The certificate is public, so this is what proves the phone holds its key.
    fn verify_tls13_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(message, cert, dss, &self.provider.signature_verification_algorithms)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider.signature_verification_algorithms.supported_schemes()
    }
}

// ring builds on Windows without extra tools. Its missing post-quantum key exchange isn't offered by Android either.
#[allow(deprecated)]
pub fn tls(id: &Identity, gate: Arc<Gate>) -> Result<Arc<ServerConfig>, Error> {
    let provider = Arc::new(ring::default_provider());
    let mut c = ServerConfig::builder_with_provider(provider.clone())
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .with_client_cert_verifier(Arc::new(Pinned { gate, provider }))
        .with_single_cert(vec![CertificateDer::from(id.cert.clone())], PrivatePkcs8KeyDer::from(id.key.clone()).into())?;
    // A resumed session would skip the check above, so an unpaired phone could still get in.
    c.send_tls13_tickets = 0;
    c.session_storage = Arc::new(NoServerSessionStorage {});
    Ok(Arc::new(c))
}

/// Accepts the one certificate it was made for, or any when pairing, where people compare digits instead.
#[derive(Debug)]
struct Expected {
    fingerprint: Option<String>,
    provider: Arc<CryptoProvider>,
}

impl ServerCertVerifier for Expected {
    fn verify_server_cert(&self, leaf: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: &ServerName<'_>, _: &[u8], _: UnixTime) -> Result<ServerCertVerified, Error> {
        match &self.fingerprint {
            Some(f) if *f != sha256_hex(leaf) => Err(Error::InvalidCertificate(CertificateError::ApplicationVerificationFailure)),
            _ => Ok(ServerCertVerified::assertion()),
        }
    }

    fn verify_tls12_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.3 only".into()))
    }

    fn verify_tls13_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(message, cert, dss, &self.provider.signature_verification_algorithms)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider.signature_verification_algorithms.supported_schemes()
    }
}

#[allow(deprecated)]
pub fn client(id: &Identity, fingerprint: Option<String>) -> Result<Arc<ClientConfig>, Error> {
    let provider = Arc::new(ring::default_provider());
    let mut c = ClientConfig::builder_with_provider(provider.clone())
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(Expected { fingerprint, provider }))
        .with_client_auth_cert(vec![CertificateDer::from(id.cert.clone())], PrivatePkcs8KeyDer::from(id.key.clone()).into())?;
    // Resuming would skip the certificate check.
    c.resumption = Resumption::disabled();
    Ok(Arc::new(c))
}

const VIRTUAL: [&str; 10] = ["vethernet", "wsl", "hyper-v", "virtualbox", "vmware", "docker", "tailscale", "zerotier", "bridge", "utun"];

/// Best guess first: the phone tries these in order and remembers four.
pub fn hosts() -> Vec<String> {
    // Connecting a UDP socket sends nothing; it only asks the system which address it would use.
    let main = UdpSocket::bind("0.0.0.0:0").and_then(|s| s.connect("192.0.2.1:9").and_then(|_| s.local_addr())).ok().map(|a| a.ip());
    let mut all: Vec<(bool, bool, Ipv4Addr)> = if_addrs::get_if_addrs().unwrap_or_default().into_iter().filter_map(|i| {
        let std::net::IpAddr::V4(ip) = i.ip() else { return None };
        let name = i.name.to_lowercase();
        (!ip.is_loopback() && !ip.is_link_local()).then(|| (VIRTUAL.iter().any(|v| name.contains(v)), Some(i.ip()) != main, ip))
    }).collect();
    all.sort();
    all.into_iter().take(4).map(|(_, _, ip)| ip.to_string()).collect()
}

pub const SERVICE: &str = "_twining._tcp.local.";

/// The start of the fingerprint, enough to tell computers apart.
pub fn short(fingerprint: &str) -> &str {
    fingerprint.get(..16).unwrap_or(fingerprint)
}

/// Leaves out addresses nobody can reach us on. A Mac may try only the first one it hears.
pub fn discovery() -> Option<ServiceDaemon> {
    let d = ServiceDaemon::new().ok()?;
    d.disable_interface(vec![IfKind::IPv6, IfKind::LoopbackV4, IfKind::LoopbackV6]).ok()?;
    Some(d)
}

/// Returns the full name, needed to withdraw it.
pub fn advertise(d: &ServiceDaemon, name: &str, port: u16, fingerprint: &str) -> Option<String> {
    let host = format!("twining-{:08x}.local.", rand::random::<u32>());
    let info = ServiceInfo::new(SERVICE, name, &host, "", port, &[("id", short(fingerprint))][..]).ok()?.enable_addr_auto();
    let full = info.get_fullname().to_string();
    d.register(info).ok()?;
    Some(full)
}

pub fn pair_link(hosts: &[String], port: u16, fingerprint: &str, secret: &str, name: &str) -> String {
    let name: String = name.bytes().map(|b| if b.is_ascii_alphanumeric() || b"-._~".contains(&b) { (b as char).to_string() } else { format!("%{b:02X}") }).collect();
    format!("twining://pair?v=1&h={}&p={port}&f={fingerprint}&s={secret}&n={name}", hosts.join(","))
}

#[cfg(test)]
mod tests {
    #[test]
    fn link() {
        let l = super::pair_link(&["10.0.0.2".into(), "10.0.0.3".into()], 47811, "ab", "s-_", "Ann's PC + é");
        assert_eq!(l, "twining://pair?v=1&h=10.0.0.2,10.0.0.3&p=47811&f=ab&s=s-_&n=Ann%27s%20PC%20%2B%20%C3%A9");
    }
}
