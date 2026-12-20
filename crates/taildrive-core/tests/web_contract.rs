use taildrive_core::models::{FileItem, FileType, SyncMode};

#[test]
fn web_fixture_matches_wire_format() {
    let wire: serde_json::Value =
        serde_json::from_str(include_str!("../../../fixtures/file-item.json")).unwrap();
    let item: FileItem = serde_json::from_value(wire.clone()).unwrap();
    assert_eq!(item.kind, FileType::Folder);
    assert_eq!(item.sync_mode, SyncMode::OnlineOnly);
    assert_eq!(serde_json::to_value(item).unwrap(), wire);
}
