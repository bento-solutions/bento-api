package com.bento.crm.identity.service;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.model.UserRole;
import com.bento.crm.identity.dto.UpdateOwnProfileRequest;
import com.bento.crm.identity.dto.UpdateUserRequest;
import com.bento.crm.identity.dto.UserDirectoryEntryDto;
import com.bento.crm.identity.dto.UserResponseDto;
import com.bento.crm.identity.mapper.UserMapper;
import com.bento.crm.identity.model.AppUser;
import com.bento.crm.identity.repository.AppUserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UserService {

    private final AppUserRepository userRepository;
    private final com.bento.crm.identity.repository.RefreshTokenRepository refreshTokenRepository;
    private final UserMapper userMapper;
    private final com.bento.crm.access.AccessService accessService;

    public UserResponseDto getUserById(UUID userId) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        AppUser user = userRepository.findByOrganizationIdAndId(orgId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        return userMapper.toResponseDto(user);
    }

    @Transactional
    public UserResponseDto updateUser(UUID userId, UpdateUserRequest request) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        AppUser user = userRepository.findByOrganizationIdAndId(orgId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        UserRole newRole = request.getRole() != null ? UserRole.valueOf(request.getRole()) : null;
        if (newRole != null) accessService.guardRoleChange(userId, newRole);
        // Check before changing anything: a change made first is flushed by the lock query, which
        // would lock this admin's row ahead of the others and let two self-demotions deadlock.
        if (newRole != null && newRole != UserRole.ADMIN) {
            ensureAnotherActiveAdminRemains(user);
        }

        user.setDisplayName(request.getDisplayName());
        user.setPhone(request.getPhone());
        user.setJobTitle(request.getJobTitle());
        if (request.getLanguage() != null) {
            user.setLanguage(request.getLanguage());
        }
        if (newRole != null) {
            user.setRole(newRole);
        }
        user.setTeamId(request.getTeamId() != null && !request.getTeamId().isBlank() ? UUID.fromString(request.getTeamId()) : null);

        user = userRepository.save(user);
        return userMapper.toResponseDto(user);
    }

    @Transactional
    public UserResponseDto updateOwnProfile(UUID userId, UpdateOwnProfileRequest request) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        AppUser user = userRepository.findByOrganizationIdAndId(orgId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        if (request.getDisplayName() != null) {
            user.setDisplayName(request.getDisplayName());
        }
        if (request.getPhone() != null) {
            user.setPhone(request.getPhone());
        }
        if (request.getJobTitle() != null) {
            user.setJobTitle(request.getJobTitle());
        }
        if (request.getLanguage() != null) {
            user.setLanguage(request.getLanguage());
        }

        user = userRepository.save(user);
        return userMapper.toResponseDto(user);
    }

    public Page<UserResponseDto> listUsers(Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return userRepository.findByOrganizationId(orgId, pageable)
                .map(userMapper::toResponseDto);
    }

    /** Every member of the organization (deactivated ones too, so a former owner still resolves to a name). */
    public List<UserDirectoryEntryDto> listDirectory() {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return userRepository.findByOrganizationId(orgId).stream()
                .map(u -> UserDirectoryEntryDto.builder()
                        .id(u.getId())
                        .displayName(u.getDisplayName())
                        .initials(userMapper.deriveInitials(u))
                        .avatarColor(u.getAvatarColor())
                        .teamId(u.getTeamId())
                        .isActive(u.getIsActive())
                        .build())
                .toList();
    }

    @Transactional
    public void deactivateUser(UUID userId) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        AppUser user = userRepository.findByOrganizationIdAndId(orgId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        ensureAnotherActiveAdminRemains(user);

        user.setIsActive(false);
        userRepository.save(user);
    }

    /**
     * The person leaves the Organization this Membership belongs to: the Membership is deactivated
     * and its sessions end. Their other Organizations are untouched, and an admin can invite them
     * back later.
     */
    @Transactional
    public void leave(AppUser membership) {
        ensureAnotherActiveAdminRemains(membership);
        membership.setIsActive(false);
        userRepository.save(membership);
        refreshTokenRepository.revokeAllForUser(membership.getId(), java.time.Instant.now());
    }

    /**
     * An Organization always keeps at least one active admin. Call this before any change that
     * would take {@code member} out of that set. It locks the Organization's active admins, so two
     * admins demoting or deactivating each other at the same moment can't both succeed.
     */
    private void ensureAnotherActiveAdminRemains(AppUser member) {
        if (member.getRole() != UserRole.ADMIN || !Boolean.TRUE.equals(member.getIsActive())) {
            return;
        }
        boolean anotherRemains = userRepository.lockActiveAdmins(member.getOrganizationId()).stream()
                .anyMatch(admin -> !admin.getId().equals(member.getId()));
        if (!anotherRemains) {
            throw new IllegalStateException("Can't remove the last admin. Assign another admin first.");
        }
    }
}
