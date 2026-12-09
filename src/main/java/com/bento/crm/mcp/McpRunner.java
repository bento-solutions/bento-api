package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.whatsapp.service.WaActor;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * Runs a tool's work the way a REST request made with the same token would run: the token's
 * organization in {@link TenantContext} and Hibernate's organization filter, and its owner (with
 * the token's authorities) as the authenticated user, all inside one transaction.
 *
 * <p>The business services read those request-scoped values, and an MCP tool call may run on a
 * thread the request never touched, so they are set here around the call and cleared after it.
 * The required authority is checked first, as the REST endpoint's {@code @PreAuthorize} would.
 */
@Component
public class McpRunner {

    private final EntityManager entityManager;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;

    public McpRunner(EntityManager entityManager, PlatformTransactionManager transactionManager) {
        this.entityManager = entityManager;
        this.writes = new TransactionTemplate(transactionManager);
        // Not read-only: some reports set up defaults on first use (the chart of accounts, for one).
        this.reads = new TransactionTemplate(transactionManager);
    }

    /** Read-only work, allowed if the token's authorities include any of {@code anyOfAuthorities}. */
    public <T> T read(ApiTokenPrincipal caller, Supplier<T> work, String... anyOfAuthorities) {
        return run(caller, reads, work, anyOfAuthorities);
    }

    /** Work that changes data, allowed if the token's authorities include any of {@code anyOfAuthorities}. */
    public <T> T write(ApiTokenPrincipal caller, Supplier<T> work, String... anyOfAuthorities) {
        return run(caller, writes, work, anyOfAuthorities);
    }

    private <T> T run(ApiTokenPrincipal caller, TransactionTemplate tx, Supplier<T> work, String... anyOfAuthorities) {
        if (anyOfAuthorities.length > 0
                && java.util.Arrays.stream(anyOfAuthorities).noneMatch(caller.authorities()::contains)) {
            throw new McpCaller.McpToolException("Your Bento role does not allow this (" + String.join(" or ", anyOfAuthorities) + ")");
        }
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(caller.userId().toString(), null,
                caller.authorities().stream().map(SimpleGrantedAuthority::new).toList());
        auth.setDetails(new WaActor.ApiTokenDetails(caller.tokenId()));
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        TenantContext.setCurrentOrganizationId(caller.organizationId());
        try {
            return tx.execute(status -> {
                entityManager.unwrap(Session.class).enableFilter("organizationFilter")
                        .setParameter("organizationId", caller.organizationId());
                return work.get();
            });
        } catch (McpCaller.McpToolException e) {
            throw e;
        } catch (ResourceNotFoundException e) {
            throw new McpCaller.McpToolException(e.getMessage() == null ? "Not found" : e.getMessage());
        } catch (AccessDeniedException e) {
            throw new McpCaller.McpToolException("Not allowed: " + e.getMessage());
        } catch (IllegalArgumentException | IllegalStateException e) {
            // The services' own validation messages ("Invoice X from this supplier is already booked", ...).
            throw new McpCaller.McpToolException(e.getMessage());
        } finally {
            TenantContext.clear();
            SecurityContextHolder.setContext(previous);
        }
    }
}
