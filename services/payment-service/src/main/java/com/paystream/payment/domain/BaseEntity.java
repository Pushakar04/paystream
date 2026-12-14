package com.paystream.payment.domain;

import com.paystream.common.id.UuidV7;
import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Transient;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * Entities get their UUIDv7 id in the constructor, not from the database. {@link Persistable} tells
 * Spring Data an entity is new without an extra SELECT (same as merchant-service; each service owns
 * its persistence code).
 */
@MappedSuperclass
public abstract class BaseEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id = UuidV7.next();

    @Transient private boolean isNew = true;

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public boolean equals(Object o) {
        return this == o
                || (o != null && getClass() == o.getClass() && id.equals(((BaseEntity) o).id));
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }
}
