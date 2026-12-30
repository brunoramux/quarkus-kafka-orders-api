package com.example.orders.customer;

import com.example.orders.common.error.NotFoundException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Resolve o {@link Customer} da identidade autenticada (OIDC ou autenticação própria)
 * e faz provisionamento just-in-time na primeira requisição.
 */
@ApplicationScoped
public class CurrentCustomerService {

    private static final Logger LOG = Logger.getLogger(CurrentCustomerService.class);

    private final CustomerRepository customers;
    private final EntityManager entityManager;
    private final SecurityIdentity identity;
    private final Instance<JsonWebToken> jsonWebToken;
    private final Clock clock;

    @Inject
    public CurrentCustomerService(CustomerRepository customers, EntityManager entityManager,
                                  SecurityIdentity identity, Instance<JsonWebToken> jsonWebToken, Clock clock) {
        this.customers = customers;
        this.entityManager = entityManager;
        this.identity = identity;
        this.jsonWebToken = jsonWebToken;
        this.clock = clock;
    }

    @Transactional
    public Customer requireCurrent() {
        if (identity.isAnonymous()) {
            throw new IllegalStateException("Não há identidade autenticada na requisição");
        }
        String provider = claimOrAttribute("auth_provider", "oidc");
        String subject = claimOrAttribute("sub", identity.getPrincipal().getName());
        String email = claimOrAttribute("email", subject + "@unknown.local");
        String name = claimOrAttribute("name", email);

        Customer customer = customers.findByAuthIdentity(provider, subject).orElse(null);
        if (customer != null) {
            return customer;
        }

        // Upsert atômico evita erro de constraint quando duas primeiras requisições chegam juntas.
        Instant now = clock.instant();
        UUID id = UUID.randomUUID();
        entityManager.createNativeQuery("""
                        INSERT INTO customers (id, auth_provider, auth_subject, email, name, created_at, updated_at)
                        VALUES (:id, :provider, :subject, :email, :name, :now, :now)
                        ON CONFLICT (auth_provider, auth_subject) DO NOTHING
                        """)
                .setParameter("id", id)
                .setParameter("provider", provider)
                .setParameter("subject", subject)
                .setParameter("email", email)
                .setParameter("name", name)
                .setParameter("now", now)
                .executeUpdate();
        Customer created = customers.findByAuthIdentity(provider, subject)
                .orElseThrow(() -> new IllegalStateException("Falha ao provisionar cliente para " + subject));
        LOG.infof("Cliente provisionado id=%s provider=%s", created.getId(), provider);
        return created;
    }

    public UUID requireCurrentId() {
        return requireCurrent().getId();
    }

    public boolean isStaff() {
        return identity.hasRole("admin") || identity.hasRole("support");
    }

    public boolean isAdmin() {
        return identity.hasRole("admin");
    }

    public Customer findById(UUID id) {
        Customer customer = customers.findById(id);
        if (customer == null) {
            throw new NotFoundException("CUSTOMER_NOT_FOUND", "Cliente não encontrado: " + id);
        }
        return customer;
    }

    public String currentSubjectForAudit() {
        return identity.isAnonymous() ? "anonymous" : identity.getPrincipal().getName();
    }

    /**
     * OIDC expõe os claims no JsonWebToken; a autenticação própria e o
     * @TestSecurity os colocam como atributos da SecurityIdentity.
     */
    private String claimOrAttribute(String name, String fallback) {
        if (jsonWebToken.isResolvable()) {
            Object claim = jsonWebToken.get().getClaim(name);
            if (claim != null && !claim.toString().isBlank()) {
                return claim.toString();
            }
        }
        Object value = identity.getAttribute(name);
        if (value == null || value.toString().isBlank()) {
            return fallback;
        }
        return value.toString();
    }
}
