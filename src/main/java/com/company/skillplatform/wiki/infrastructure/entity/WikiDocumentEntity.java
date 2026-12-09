package com.company.skillplatform.wiki.infrastructure.entity;

import com.company.skillplatform.common.infrastructure.entity.BaseJpaEntity;
import com.company.skillplatform.user.infrastructure.entity.IamUserEntity;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "wiki_document")
public class WikiDocumentEntity extends BaseJpaEntity {
    @Column(nullable = false, length = 255) private String title;
    @Column(name = "team_id") private Long teamId;
    @Column(name = "platform_visible", nullable = false) private boolean platformVisible;
    @Enumerated(EnumType.STRING) @Column(name = "knowledge_category", nullable = false, length = 32) private com.company.skillplatform.wiki.domain.WikiKnowledgeCategory knowledgeCategory = com.company.skillplatform.wiki.domain.WikiKnowledgeCategory.OTHER;
    @Column(nullable = false, length = 32) private String status = "ACTIVE";
    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "parent_id") private WikiDocumentEntity parent;
    @Column(name = "source_system", length = 128) private String sourceSystem;
    @Column(name = "source_resource_id", length = 255) private String sourceResourceId;
    @Column(name = "source_entry_path", length = 512) private String sourceEntryPath;
    @Column(name = "deleted_at") private Instant deletedAt;
    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "current_revision_id") private WikiDocumentRevisionEntity currentRevision;
    @Version @Column(name = "version_no", nullable = false) private int versionNo;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "created_by") private IamUserEntity createdBy;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "updated_by") private IamUserEntity updatedBy;

    protected WikiDocumentEntity() {}
    public WikiDocumentEntity(String title, Long teamId, boolean platformVisible, IamUserEntity actor) {
        this.title = title; this.teamId = teamId; this.platformVisible = platformVisible;
        this.createdBy = actor; this.updatedBy = actor;
    }
    public void update(String title, IamUserEntity actor) { this.title = title; this.updatedBy = actor; }
    public void setCurrentRevision(WikiDocumentRevisionEntity revision, IamUserEntity actor) { this.currentRevision = revision; this.updatedBy = actor; }
    public void publishToPlatform(IamUserEntity actor) { this.platformVisible = true; this.updatedBy = actor; }
    public void archive(IamUserEntity actor) { this.status = "ARCHIVED"; this.deletedAt = Instant.now(); this.updatedBy = actor; }
    public void setParent(WikiDocumentEntity parent, IamUserEntity actor) { this.parent = parent; this.updatedBy = actor; }
    public void setExternalSource(String sourceSystem, String resourceId, String entryPath) { this.sourceSystem = sourceSystem; this.sourceResourceId = resourceId; this.sourceEntryPath = entryPath; }
    public com.company.skillplatform.wiki.domain.WikiKnowledgeCategory getKnowledgeCategory() { return knowledgeCategory; }
    public void setKnowledgeCategory(com.company.skillplatform.wiki.domain.WikiKnowledgeCategory value, IamUserEntity actor) { this.knowledgeCategory = value; this.updatedBy = actor; }
    public String getTitle() { return title; }
    public Long getTeamId() { return teamId; } public boolean isPlatformVisible() { return platformVisible; }
    @jakarta.persistence.Column(name="external_platform_active",nullable=false) private boolean externalPlatformActive=true;
    public boolean isExternalPlatformVisible() { return platformVisible && externalPlatformActive; }
    public String getStatus() { return status; } public WikiDocumentRevisionEntity getCurrentRevision() { return currentRevision; }
    public WikiDocumentEntity getParent() { return parent; } public String getSourceSystem() { return sourceSystem; }
    public String getSourceResourceId() { return sourceResourceId; } public String getSourceEntryPath() { return sourceEntryPath; } public Instant getDeletedAt() { return deletedAt; }
    public int getVersionNo() { return versionNo; } public IamUserEntity getCreatedBy() { return createdBy; }
}
