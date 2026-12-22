package com.anode.factory.worker;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** A host executing runs, with its own credential (revoked by deactivating it). */
@Entity
@Table(name = "workers")
public class Worker {

    @Id private UUID id;

    @Column(nullable = false, unique = true)
    private String name;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "created_by", nullable = false)
    private String createdBy;

    /** What the worker last reported: its version, run slots and runs in progress. */
    private String version;

    private String image;

    private Integer slots;

    private Integer busy;

    @Column(name = "last_heartbeat_at")
    private Instant lastHeartbeatAt;

    /** A draining worker claims no new run; it finishes its own. */
    @Column(nullable = false)
    private boolean draining;

    /** The fleet that started it, and its instance there; null for a worker registered by hand. */
    private String fleet;

    @Column(name = "instance_id")
    private String instanceId;

    /** Retired: draining until idle, then its instance is stopped (and its token revoked). */
    @Column(nullable = false)
    private boolean retiring;

    @Column(name = "terminated_at")
    private Instant terminatedAt;

    protected Worker() {}

    Worker(String name, String createdBy, Instant now) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.createdBy = createdBy;
        this.createdAt = now;
        this.active = true;
    }

    void revoke() {
        this.active = false;
    }

    void launched(String fleet, String instanceId) {
        this.fleet = fleet;
        this.instanceId = instanceId;
    }

    void retire(boolean retiring) {
        this.retiring = retiring;
        this.draining = retiring;
    }

    void terminated(Instant now) {
        this.terminatedAt = now;
        this.active = false;
        this.draining = true;
    }

    public String fleet() {
        return fleet;
    }

    public String instanceId() {
        return instanceId;
    }

    public boolean retiring() {
        return retiring;
    }

    public Instant terminatedAt() {
        return terminatedAt;
    }

    void heartbeat(String version, String image, int slots, int busy, Instant now) {
        this.version = version;
        this.image = image;
        this.slots = slots;
        this.busy = busy;
        this.lastHeartbeatAt = now;
    }

    void drain(boolean draining) {
        this.draining = draining;
        if (!draining) {
            this.retiring = false;
        }
    }

    public String version() {
        return version;
    }

    public String image() {
        return image;
    }

    public Integer slots() {
        return slots;
    }

    public Integer busy() {
        return busy;
    }

    public Instant lastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public boolean draining() {
        return draining;
    }

    public UUID id() {
        return id;
    }

    public String name() {
        return name;
    }

    public boolean active() {
        return active;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public String createdBy() {
        return createdBy;
    }
}
