package com.bento.crm.identity.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserResponseDto {
    private UUID id;

    @JsonProperty("organization_id")
    private UUID organizationId;

    private String email;

    @JsonProperty("display_name")
    private String displayName;

    private String initials;

    @JsonProperty("avatar_color")
    private String avatarColor;

    private String role;

    @JsonProperty("team_id")
    private UUID teamId;

    @JsonProperty("is_active")
    private Boolean isActive;

    private String phone;

    @JsonProperty("job_title")
    private String jobTitle;

    private String language;

    @JsonProperty("last_active_at")
    private String lastActiveAt;

    /** The signed-in user's rights (login and /auth/me only): their job role's access roles, or their Bento role's. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<String> authorities;

    /** The signed-in user's job role code (login and /auth/me only); absent while they keep their Bento role's rights. */
    /** Login and /auth/me only: someone reports to this user's employee record in Hierarchies (they see Validation). */
    @JsonProperty("team_manager")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean teamManager;

    /** Login and /auth/me only: this user's employee record follows an opening as hiring manager (they see Recruitment). */
    @JsonProperty("hiring_manager")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean hiringManager;

    @JsonProperty("job_role")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String jobRole;
}
