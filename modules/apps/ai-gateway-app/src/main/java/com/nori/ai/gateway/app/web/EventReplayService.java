package com.nori.ai.gateway.app.web;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import com.nori.ai.gateway.persistence.repository.*;
import java.time.Clock;
import java.util.List;

public final class EventReplayService {
    private final JobEventRepository events;
    private final JobRepository jobs;
    private final Clock clock;
    public EventReplayService(JobEventRepository events,JobRepository jobs,Clock clock){this.events=events;this.jobs=jobs;this.clock=clock;}
    public void assertAccess(VerifiedSystemScope scope,String job){
        if(!scope.validAt(clock.instant())||jobs.find(scope,job).isEmpty())throw new UniformNotFound();
    }
    public long cursor(VerifiedSystemScope scope,String jobId,String lastEventId){
        assertAccess(scope,jobId);
        if(lastEventId==null)return 0;
        final long id;
        try{id=Long.parseLong(lastEventId);}catch(NumberFormatException invalid){throw new UniformNotFound();}
        if(id<=0||!events.contains(scope,jobId,id))throw new UniformNotFound();
        return id;
    }
    public List<JobEventRepository.Event> after(VerifiedSystemScope scope,String job,long cursor){return events.findAfter(scope,job,cursor);}
    public List<JobEventRepository.Event> next(VerifiedSystemScope scope,String job,long cursor,int bytes){assertAccess(scope,job);return events.findAfter(scope,job,cursor,1,bytes);}
    public boolean terminal(VerifiedSystemScope scope,String job){return jobs.find(scope,job).map(value->!java.util.Set.of("QUEUED","RUNNING").contains(value.status())).orElseThrow(UniformNotFound::new);}
}
