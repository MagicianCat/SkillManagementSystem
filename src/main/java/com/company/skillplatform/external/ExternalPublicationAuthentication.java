package com.company.skillplatform.external;

import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** Created only while running a claimed external publication task. */
public final class ExternalPublicationAuthentication extends UsernamePasswordAuthenticationToken {
    private final long jobId;
    private final long leaseToken;

    ExternalPublicationAuthentication(long actor, long jobId, long leaseToken) {
        super(actor,null,List.of(new SimpleGrantedAuthority("admin:identity"),
                new SimpleGrantedAuthority("skill:upload"),new SimpleGrantedAuthority("skill:edit"),
                new SimpleGrantedAuthority("skill:browse")));
        this.jobId = jobId;
        this.leaseToken = leaseToken;
    }

    public long jobId() { return jobId; }
    public long leaseToken() { return leaseToken; }
}
