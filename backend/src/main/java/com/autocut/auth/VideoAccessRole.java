package com.autocut.auth;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Bốn vai trò trên một video (F02 FR-2) và tập quyền của mỗi vai trò.
 *
 * <p>Khai báo tường minh từng tập thay vì suy ra từ thứ tự enum {@link Permission}:
 * REVIEW và EDIT không lồng nhau, nên mọi cách "suy ra theo bậc" đều sai một
 * trong hai. Bảng dưới đây chép đúng bảng FR-2 của spec.
 */
public enum VideoAccessRole {

    OWNER(EnumSet.of(
            Permission.VIEW, Permission.DOWNLOAD, Permission.COMMENT,
            Permission.REVIEW, Permission.EDIT, Permission.MANAGE)),

    EDITOR(EnumSet.of(
            Permission.VIEW, Permission.DOWNLOAD, Permission.COMMENT,
            Permission.EDIT)),

    REVIEWER(EnumSet.of(
            Permission.VIEW, Permission.DOWNLOAD, Permission.COMMENT,
            Permission.REVIEW)),

    VIEWER(EnumSet.of(
            Permission.VIEW, Permission.DOWNLOAD));

    private final Set<Permission> permissions;

    VideoAccessRole(Set<Permission> permissions) {
        this.permissions = Collections.unmodifiableSet(permissions);
    }

    public Set<Permission> permissions() {
        return permissions;
    }

    public boolean allows(Permission permission) {
        return permissions.contains(permission);
    }

    /** Chỉ OWNER được cấp/thu hồi quyền và xoá video (FR-2). */
    public boolean isOwner() {
        return this == OWNER;
    }
}
