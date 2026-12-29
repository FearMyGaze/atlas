use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;
use std::sync::Arc;

use crate::extractors::{AuthUser, RequestBody};
use crate::http::{new_id, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{Folder, PbTime, Permission};
use crate::validation::{is_safe_id, validate_file_name};

pub async fn create_folder(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        name: String,
        parent_id: Option<String>,
    }
    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.name.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "FOLDER_NAME_REQUIRED");
    }
    if !validate_file_name(&req.name) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    let parent_id = req.parent_id.filter(|id| !id.is_empty());
    if let Some(parent_id) = parent_id.as_deref() {
        if !is_safe_id(parent_id) {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        match state.auth.get_folder(parent_id).await {
            Ok(Some(parent)) if parent.user_id == user_id => {}
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
    }

    if let Err(_err) = state.store.ensure_user_dirs(&user_id).await {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let folder = Folder {
        id: new_id(),
        user_id,
        parent_id,
        name: req.name,
        created_at: PbTime::now(),
    };
    if state.auth.create_folder(&folder).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::CREATED, json!(folder))
}

pub async fn list_folders(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let folders = match state.auth.list_folder_records(&user_id).await {
        Ok(folders) => folders,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if folders.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_FOLDERS");
    }
    write_json_value(StatusCode::OK, json!(folders))
}

pub async fn get_folder(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(folder_id): Path<String>,
) -> Response {
    let folder = match state.auth.get_folder(&folder_id).await {
        Ok(Some(folder)) => folder,
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let owner_id = folder.user_id.clone();
    if owner_id != user_id {
        match state
            .auth
            .get_permission("folder", &folder_id, &user_id)
            .await
        {
            Ok(Some(_)) => {}
            Ok(None) => {
                return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND")
            }
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
    }

    let files = match state
        .auth
        .list_file_records(&owner_id, Some(&folder_id), false)
        .await
    {
        Ok(files) => files,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    let sub_folders = match state
        .auth
        .list_sub_folder_records(&owner_id, &folder_id)
        .await
    {
        Ok(folders) => folders,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    write_json_value(
        StatusCode::OK,
        json!({
            "folder": folder,
            "files": files,
            "folders": sub_folders,
        }),
    )
}

pub async fn list_shared_folders(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let perms = match state
        .auth
        .list_permissions_for_user(&user_id, "folder")
        .await
    {
        Ok(perms) => perms,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if perms.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_SHARED_FOLDERS");
    }

    let ids: Vec<String> = perms.into_iter().map(|p| p.resource_id).collect();
    let folders = match state.auth.list_folders_by_ids(&ids).await {
        Ok(folders) => folders,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if folders.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_SHARED_FOLDERS");
    }
    write_json_value(StatusCode::OK, json!(folders))
}

pub async fn share_folder(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(folder_id): Path<String>,
    body: RequestBody,
) -> Response {
    let folder = match state.auth.get_folder(&folder_id).await {
        Ok(Some(folder)) if folder.user_id == user_id => folder,
        Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    let _ = folder;

    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        user_id: String,
        permission: String,
    }
    let req: Req = match read_json::<Req>(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.user_id.is_empty() || !is_safe_id(&req.user_id) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.permission != "view" && req.permission != "write" {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_PERMISSION");
    }
    if req.user_id == user_id {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let perm = Permission {
        id: new_id(),
        resource_type: "folder".to_string(),
        resource_id: folder_id,
        user_id: req.user_id,
        granted_by: user_id,
        permission: req.permission,
        created_at: PbTime::now(),
    };
    if state.auth.create_permission(&perm).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::CREATED, json!(perm))
}

pub async fn revoke_share_folder(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(folder_id): Path<String>,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    let folder = match state.auth.get_folder(&folder_id).await {
        Ok(Some(folder)) if folder.user_id == user_id => folder,
        Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    let _ = folder;

    let target_user_id = params.get("user_id").cloned().unwrap_or_default();
    if target_user_id.is_empty() || !is_safe_id(&target_user_id) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    if state
        .auth
        .delete_permission("folder", &folder_id, &target_user_id)
        .await
        .is_err()
    {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!({"status": "revoked"}))
}

pub async fn update_folder(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(folder_id): Path<String>,
    body: RequestBody,
) -> Response {
    let mut folder = match state.auth.get_folder(&folder_id).await {
        Ok(Some(folder)) if folder.user_id == user_id => folder,
        Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        name: String,
        parent_id: Option<String>,
    }
    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };

    if !req.name.is_empty() {
        if !validate_file_name(&req.name) {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        folder.name = req.name;
    }
    let new_parent = req.parent_id.filter(|id| !id.is_empty());
    if let Some(parent_id) = new_parent.as_deref() {
        if !is_safe_id(parent_id) || parent_id == folder_id {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        match state.auth.get_folder(parent_id).await {
            Ok(Some(parent)) if parent.user_id == user_id => {}
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
        let all_folders = state
            .auth
            .list_folder_records(&user_id)
            .await
            .unwrap_or_default();
        fn is_descendant(all: &[Folder], ancestor_id: &str, candidate_id: &str) -> bool {
            for f in all {
                if f.parent_id.as_deref() == Some(ancestor_id)
                    && (f.id == candidate_id || is_descendant(all, &f.id, candidate_id))
                {
                    return true;
                }
            }
            false
        }
        if is_descendant(&all_folders, &folder_id, parent_id) {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
    }
    folder.parent_id = new_parent;

    if state.auth.update_folder(&folder).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!(folder))
}

pub async fn delete_folder(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(folder_id): Path<String>,
) -> Response {
    match state.auth.get_folder(&folder_id).await {
        Ok(Some(folder)) if folder.user_id == user_id => {}
        Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    }

    let all_folders = state
        .auth
        .list_folder_records(&user_id)
        .await
        .unwrap_or_default();
    fn collect_descendants(all: &[Folder], parent_id: &str) -> Vec<String> {
        let mut ids = Vec::new();
        for f in all {
            if f.parent_id.as_deref() == Some(parent_id) {
                ids.push(f.id.clone());
                ids.extend(collect_descendants(all, &f.id));
            }
        }
        ids
    }
    let descendants = collect_descendants(&all_folders, &folder_id);
    let mut all_folder_ids = vec![folder_id];
    all_folder_ids.extend(descendants);

    let mut total_size: i64 = 0;
    for fid in &all_folder_ids {
        let files = state
            .auth
            .list_file_records(&user_id, Some(fid), true)
            .await
            .unwrap_or_default();
        for f in files {
            let _ = state.store.delete_file(&user_id, &f.id, &f.file_type).await;
            let _ = state.store.delete_thumbnail(&user_id, &f.id).await;
            let _ = state.auth.delete_file_keys_for_file(&f.id).await;
            let _ = state.auth.delete_file_record(&f.id).await;
            if f.status != "deleted" {
                total_size += f.size;
            }
        }
    }
    for fid in &all_folder_ids {
        let _ = state
            .auth
            .delete_permissions_for_resource("folder", fid)
            .await;
        let _ = state.auth.delete_folder_record(fid).await;
    }
    if total_size > 0 {
        let _ = state.auth.update_usage(&user_id, -total_size).await;
    }

    write_json_value(StatusCode::OK, json!({"status": "deleted"}))
}
