package scamshield.pipeline.analysis;

import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import scamshield.pipeline.result.ResultApplier;

class ExecutorRunnerTest {
    @Test
    void agentFailureIsAppliedOnceWithoutReleasingForRetry() throws Exception {
        var jobs = mock(JobRepository.class);
        var agent = mock(AgentClient.class);
        var applier = mock(ResultApplier.class);
        var lease = new Lease(1, "call", 7, 7, 1, "token", 0);
        var request = new AnalysisRequest("call", 1, 1, 7, 7, List.of(),
                List.of(new AnalysisRequest.Turn(7, "SPEECH", "p2", "text", null)), null, 0);
        when(jobs.snapshot(lease)).thenReturn(request);
        when(agent.analyze(eq(request), any())).thenThrow(new IllegalStateException("agent timeout"));
        new ExecutorRunner(jobs, agent, applier, mock(AnalysisProgressPublisher.class), 1, 100).run(lease);
        verify(agent, times(1)).analyze(eq(request), any());
        verify(applier).apply(eq(lease), eq(request), argThat(r -> !r.completed() && r.score() == null
                && r.failures().getFirst().seqs().equals(List.of(7L))), any(), any());
        verify(jobs, never()).release(any(), any());
    }
}
