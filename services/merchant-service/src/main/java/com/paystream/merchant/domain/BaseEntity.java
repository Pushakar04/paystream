package com.paystream.merchant.domain;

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
 * Entities get their UUIDv7 id in the constructor, not from the database.
 *
 * <p>Why {@link Persistable}: Spring Data decides between {@code persist} (INSERT) and {@code
 * merge} (SELECT then INSERT/UPDATE) by asking "is this entity new?". Its default answer is "the id
 * is null", which is never true for us, so every save would cost an extra SELECT. Tracking newness
 * explicitly avoids that.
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
