//! What a Lumora Social server tells about players, groups and chats (`dev.lumora.social.model`). Reading is tolerant: a
//! missing or mistyped field gives its default, an entry without its key fields is skipped, so a newer server may add
//! fields. The same structs go to the web view.

use serde::Serialize;
use serde_json::Value;

use super::rules;
use crate::UiError;

pub fn text<'a>(o: &'a Value, key: &str) -> &'a str {
    o.get(key).and_then(Value::as_str).unwrap_or("")
}

pub fn num(o: &Value, key: &str) -> i64 {
    o.get(key).and_then(Value::as_i64).unwrap_or(0)
}

pub fn flag(o: &Value, key: &str) -> bool {
    o.get(key).and_then(Value::as_bool).unwrap_or(false)
}

pub fn list<T>(o: &Value, key: &str, read: impl Fn(&Value) -> Option<T>) -> Vec<T> {
    o.get(key).and_then(Value::as_array).map(|a| a.iter().filter_map(read).collect()).unwrap_or_default()
}

/// Why something failed; `retry_after` (ms) is how long the server wants the player to wait, 0 when it does not say.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Failure {
    #[serde(flatten)]
    pub error: UiError,
    #[serde(skip_serializing_if = "none")]
    pub retry_after: i64,
}

fn none(ms: &i64) -> bool {
    *ms == 0
}

impl Failure {
    pub fn new(error: UiError, retry_after: i64) -> Self {
        // more than a day is no waiting time but a mistake
        Self { error, retry_after: if (1..=86_400_000).contains(&retry_after) { retry_after } else { 0 } }
    }
}

impl From<UiError> for Failure {
    fn from(error: UiError) -> Self {
        Self::new(error, 0)
    }
}

/// How long texts may be on this server; without a word from it (older server) or with nonsense the values from before.
#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Limits {
    pub message: usize,
    pub group_name: usize,
    pub group_description: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self { message: 500, group_name: 32, group_description: 300 }
    }
}

impl Limits {
    pub fn read(o: Option<&Value>) -> Self {
        let old = Self::default();
        let limit = |key: &str, cap: usize, old: usize| {
            let n = o.and_then(|o| o.get(key)).and_then(Value::as_u64).and_then(|n| usize::try_from(n).ok());
            n.filter(|n| (1..=cap).contains(n)).unwrap_or(old)
        };
        Self {
            message: limit("message", rules::MESSAGE_CAP, old.message),
            group_name: limit("groupName", rules::GROUP_NAME_CAP, old.group_name),
            group_description: limit("groupDescription", rules::GROUP_DESCRIPTION_CAP, old.group_description),
        }
    }
}

/// The deletion of the own account that was asked for; until `due` the player can keep it.
#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
pub struct Deletion {
    pub requested: i64,
    pub due: i64,
}

impl Deletion {
    pub fn read(o: Option<&Value>) -> Option<Self> {
        let o = o?;
        Some(Self { requested: num(o, "requested").max(0), due: num(o, "due") }).filter(|d| d.due > 0)
    }
}

/// What the server says about the own account while connected.
#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Account {
    pub deletion: Option<Deletion>,
    /// End of a mute (ms), 0 = none, -1 = for good.
    pub muted_until: i64,
}

impl Account {
    pub fn read(o: &Value) -> Self {
        Self { deletion: Deletion::read(o.get("deletion")), muted_until: num(o, "mutedUntil").max(-1) }
    }
}

/// A punishment in force; `expires` 0 = for good.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Sanction {
    pub kind: &'static str,
    pub reason: String,
    pub issued: i64,
    pub expires: i64,
}

impl Sanction {
    fn read(o: &Value) -> Option<Self> {
        let kind = ["warning", "mute", "ban"].into_iter().find(|k| *k == text(o, "kind"))?;
        let reason = rules::clean(text(o, "reason"), 500, false);
        Some(Self { kind, reason, issued: num(o, "issued").max(0), expires: num(o, "expires").max(0) })
    }
}

/// The own account as `/api/v1/me` tells it.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Overview {
    #[serde(flatten)]
    pub profile: Profile,
    /// 0 when the server does not say.
    pub first_seen: i64,
    pub deletion: Option<Deletion>,
    pub sanctions: Vec<Sanction>,
}

impl Overview {
    pub fn read(o: &Value) -> Option<Self> {
        Some(Self {
            profile: Profile::read(o)?,
            first_seen: num(o, "firstSeen").max(0),
            deletion: Deletion::read(o.get("deletion")),
            sanctions: list(o, "sanctions", Sanction::read),
        })
    }
}

/// A Minecraft profile: UUID (32 hex digits, no dashes) and current name. `rank` is the Lumora rank where the server
/// tells it (oneself, friends, members of a shared group), else empty.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Profile {
    pub uuid: String,
    pub name: String,
    pub rank: &'static str,
}

impl Profile {
    /// An own account before the server said more about it.
    pub fn new(uuid: String, name: String) -> Self {
        Self { uuid, name, rank: "" }
    }

    pub fn read(o: &Value) -> Option<Self> {
        let name = text(o, "name");
        Some(Self { uuid: rules::uuid(text(o, "uuid"))?, name: rules::valid_name(name).then(|| name.to_string())?, rank: rules::rank(text(o, "rank")) })
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Activity {
    Offline,
    Launcher,
    Menu,
    Singleplayer,
    Multiplayer,
}

/// What a friend is doing; `detail` is the server address (only if the friend shares it), `mode` the chosen status.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Presence {
    pub state: Activity,
    pub detail: String,
    pub version: String,
    pub mode: &'static str,
}

impl Presence {
    pub fn read(o: Option<&Value>) -> Self {
        let empty = Value::Null;
        let o = o.unwrap_or(&empty);
        Self {
            state: match text(o, "state") {
                "LAUNCHER" => Activity::Launcher,
                "MENU" => Activity::Menu,
                "SINGLEPLAYER" => Activity::Singleplayer,
                "MULTIPLAYER" => Activity::Multiplayer,
                _ => Activity::Offline,
            },
            detail: rules::clean(text(o, "detail"), rules::PRESENCE_DETAIL_MAX, false),
            version: rules::clean(text(o, "version"), 16, false),
            mode: match text(o, "mode") {
                "busy" => "busy",
                "away" => "away",
                _ => "online",
            },
        }
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct Friend {
    #[serde(flatten)]
    pub profile: Profile,
    pub presence: Presence,
    pub since: i64,
}

impl Friend {
    pub fn read(o: &Value) -> Option<Self> {
        Some(Self { profile: Profile::read(o.get("profile")?)?, presence: Presence::read(o.get("presence")), since: num(o, "since") })
    }
}

/// A pending friend request; `incoming` = the other player asked.
#[derive(Clone, Debug, Serialize)]
pub struct FriendRequest {
    #[serde(flatten)]
    pub profile: Profile,
    pub incoming: bool,
    pub at: i64,
}

impl FriendRequest {
    pub fn read(o: &Value) -> Option<Self> {
        Some(Self { profile: Profile::read(o.get("profile")?)?, incoming: flag(o, "incoming"), at: num(o, "at") })
    }
}

pub const OWNER: &str = "owner";
pub const MEMBER: &str = "member";

/// A group role; every group has the fixed roles "owner" and "member".
#[derive(Clone, Debug, Serialize)]
pub struct Role {
    pub id: String,
    pub name: String,
    pub icon: &'static str,
    pub color: u32,
    pub manage: bool,
}

impl Role {
    fn read(o: &Value) -> Option<Self> {
        let (id, name) = (text(o, "id"), rules::clean(text(o, "name"), rules::ROLE_NAME_MAX, false));
        (rules::id(id, 16) && !name.is_empty()).then(|| Self {
            id: id.to_string(),
            name,
            icon: rules::icon(text(o, "icon")),
            color: rules::color(num(o, "color")),
            manage: flag(o, "manage"),
        })
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct Member {
    #[serde(flatten)]
    pub profile: Profile,
    pub role: String,
}

impl Member {
    fn read(o: &Value) -> Option<Self> {
        let role = text(o, "role");
        Some(Self { profile: Profile::read(o.get("profile")?)?, role: if role.is_empty() { MEMBER } else { role }.to_string() })
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct Group {
    pub id: String,
    pub conv: String,
    pub name: String,
    pub description: String,
    pub icon: &'static str,
    pub color: u32,
    pub owner: String,
    /// Owner first, then the custom roles in creation order, the plain member role last.
    pub roles: Vec<Role>,
    pub members: Vec<Member>,
    pub created: i64,
}

impl Group {
    pub fn read(o: &Value) -> Option<Self> {
        let id = text(o, "id");
        if !rules::id(id, 24) {
            return None;
        }
        let mut roles = list(o, "roles", Role::read);
        roles.sort_by_key(|r| match r.id.as_str() {
            OWNER => 0,
            MEMBER => 2,
            _ => 1,
        });
        Some(Self {
            id: id.to_string(),
            conv: format!("g:{id}"),
            name: rules::clean(text(o, "name"), rules::GROUP_NAME_CAP, false),
            description: rules::clean(text(o, "description"), rules::GROUP_DESCRIPTION_CAP, true),
            icon: rules::icon(text(o, "icon")),
            color: rules::color(num(o, "color")),
            owner: rules::uuid(text(o, "owner"))?,
            roles,
            members: list(o, "members", Member::read),
            created: num(o, "created"),
        })
    }
}

/// One chat message. Ids grow per server, so they order messages and mark read positions; a deleted message keeps its
/// place with an empty text.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct ChatMessage {
    pub id: i64,
    pub conv: String,
    pub sender: String,
    pub text: String,
    pub at: i64,
    /// When the text was last changed, 0 = never.
    pub edited: i64,
    pub deleted: bool,
}

impl ChatMessage {
    pub fn read(o: &Value) -> Option<Self> {
        let id = o.get("id").and_then(Value::as_i64).filter(|i| *i >= 0)?;
        let conv = o.get("conv").and_then(Value::as_str)?.to_string();
        let deleted = flag(o, "deleted");
        Some(Self {
            id,
            conv,
            sender: rules::uuid(text(o, "sender"))?,
            text: if deleted { String::new() } else { rules::clean(text(o, "text"), rules::MESSAGE_CAP, true) },
            at: num(o, "at"),
            edited: num(o, "edited").max(0),
            deleted,
        })
    }
}

/// Own state of a conversation: unread count, own read position, the highest position any other participant has read,
/// the newest message and whether notifications are muted.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Conversation {
    pub conv: String,
    pub unread: i64,
    pub last_read: i64,
    pub others_read: i64,
    pub last: Option<ChatMessage>,
    pub muted: bool,
}

impl Conversation {
    pub fn read(o: &Value) -> Option<Self> {
        Some(Self {
            conv: o.get("conv").and_then(Value::as_str)?.to_string(),
            unread: num(o, "unread").max(0),
            last_read: num(o, "lastRead"),
            others_read: num(o, "othersRead"),
            last: o.get("last").and_then(ChatMessage::read),
            muted: flag(o, "muted"),
        })
    }
}
