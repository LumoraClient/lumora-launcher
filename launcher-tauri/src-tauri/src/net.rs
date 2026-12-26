//! Shared HTTP client.

use std::time::Duration;

/// `LumoraLauncher/<version>`; distributors may append a contact via `LUMORA_UA_CONTACT` (as in the Java launcher).
pub fn user_agent() -> String {
    let base = format!("LumoraLauncher/{}", crate::VERSION);
    match std::env::var("LUMORA_UA_CONTACT") {
        Ok(c) if !c.trim().is_empty() => format!("{base} ({})", c.trim()),
        _ => base,
    }
}

pub fn client() -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent(user_agent())
        .connect_timeout(Duration::from_secs(15))
        .timeout(Duration::from_secs(30))
        .https_only(!cfg!(test))
        .build()
        .expect("HTTP client")
}

/// Client for game downloads: no overall timeout (large files; every request sets its own), https only.
pub fn download_client() -> reqwest::Client {
    downloads().build().expect("HTTP client")
}

/// Client for the Lumora release server: as for downloads, but it never leaves the server, as it carries a session.
pub fn release_client() -> reqwest::Client {
    let stay = reqwest::redirect::Policy::custom(|a| {
        let same = a.previous().last().is_some_and(|from| from.origin() == a.url().origin());
        if same && a.previous().len() <= 5 {
            a.follow()
        } else {
            a.stop()
        }
    });
    downloads().redirect(stay).build().expect("HTTP client")
}

fn downloads() -> reqwest::ClientBuilder {
    reqwest::Client::builder()
        .user_agent(user_agent())
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(Duration::from_secs(60))
        .https_only(!cfg!(test))
}

#[cfg(test)]
mod tests {
    use wiremock::matchers::path;
    use wiremock::{Mock, MockServer, ResponseTemplate};

    #[tokio::test]
    async fn a_session_never_goes_to_another_host() {
        let (own, other) = (MockServer::start().await, MockServer::start().await);
        let to = |url: String| ResponseTemplate::new(307).insert_header("Location", url.as_str());
        Mock::given(path("/away")).respond_with(to(format!("{}/x", other.uri()))).mount(&own).await;
        Mock::given(path("/here")).respond_with(to(format!("{}/x", own.uri()))).mount(&own).await;
        Mock::given(path("/x")).respond_with(ResponseTemplate::new(200)).mount(&own).await;
        let get = |p: &str| super::release_client().get(format!("{}{p}", own.uri())).bearer_auth("t").send();
        assert_eq!(get("/away").await.unwrap().status(), 307);
        assert!(other.received_requests().await.unwrap().is_empty());
        assert_eq!(get("/here").await.unwrap().status(), 200);
    }
}
