package org.nut.dynamatrix

import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import hudson.AbortException
import hudson.model.Result
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertSame
import static org.junit.jupiter.api.Assertions.assertTrue

class DynamatrixExceptionHandlerTest {

    @Test
    void testAgentIoExceptionIsAccountedAndRethrown() {
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.echo = { Object message -> }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix
        dsbc.startCount = 1

        IOException exception = new IOException('Stale NFS file handle')
        Method handler = Dynamatrix.getDeclaredMethod('handleAgentIoException',
            Throwable, DynamatrixSingleBuildConfig, String, String, String)
        handler.accessible = true

        InvocationTargetException thrown = invokeHandler(handler, dynamatrix, exception,
            dsbc, 'retry-stage', '', '/images/48x48/aborted.png')

        assertSame(exception, thrown?.cause)
        assertEquals('AGENT_DISCONNECTED', dsbc.dsbcResultInterim)
        Map<String, Integer> counts = dynamatrix.getCountStages(false)
        assertEquals(1, counts.COMPLETED)
        assertEquals(1, counts.AGENT_DISCONNECTED)
    }

    @Test
    void testAbortExceptionMessageIsAccountedAndRethrown() {
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.echo = { Object message -> }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix

        AbortException exception = new AbortException('ciWrapSh: agent connection problem')
        Method handler = Dynamatrix.getDeclaredMethod('handleAbortException',
            AbortException, DynamatrixSingleBuildConfig, String, String, String)
        handler.accessible = true

        InvocationTargetException thrown = invokeHandler(handler, dynamatrix, exception,
            dsbc, 'retry-stage', '', '/images/48x48/aborted.png')

        assertSame(exception, thrown?.cause)
        assertEquals('AGENT_DISCONNECTED', dsbc.dsbcResultInterim)
        Map<String, Integer> counts = dynamatrix.getCountStages(false)
        assertEquals(1, counts.COMPLETED)
        assertEquals(1, counts.AGENT_DISCONNECTED)
    }

    @Test
    void testAbortExceptionWithNoSpaceMessageIsAccountedAndRethrown() {
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.echo = { Object message -> }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix

        AbortException exception = new AbortException(
            '../libtool: write to 3 failed [No space left on device]')
        Method handler = Dynamatrix.getDeclaredMethod('handleAbortException',
            AbortException, DynamatrixSingleBuildConfig, String, String, String)
        handler.accessible = true

        InvocationTargetException thrown = invokeHandler(handler, dynamatrix, exception,
            dsbc, 'retry-stage', '', '/images/48x48/aborted.png')

        assertSame(exception, thrown?.cause)
        assertEquals('AGENT_DISCONNECTED', dsbc.dsbcResultInterim)
        Map<String, Integer> counts = dynamatrix.getCountStages(false)
        assertEquals(1, counts.COMPLETED)
        assertEquals(1, counts.AGENT_DISCONNECTED)
    }

    @Test
    void testUnhandledRetryableExceptionIsAccountedAndRethrown() {
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.echo = { Object message -> }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix
        dsbc.startCount = 1

        IOException exception = new IOException('Stale NFS file handle')
        Method handler = Dynamatrix.getDeclaredMethod('handleUnhandledBuildException',
            Throwable, DynamatrixSingleBuildConfig, String, String, Boolean, String)
        handler.accessible = true

        InvocationTargetException thrown = null
        try {
            handler.invoke(dynamatrix, exception, dsbc, 'retry-stage', '', false, '/images/48x48/aborted.png')
        } catch (InvocationTargetException invocationException) {
            thrown = invocationException
        }

        assertSame(exception, thrown?.cause)
        assertEquals('AGENT_DISCONNECTED', dsbc.dsbcResultInterim)
        Map<String, Integer> counts = dynamatrix.getCountStages(false)
        assertEquals(1, counts.COMPLETED)
        assertEquals(1, counts.AGENT_DISCONNECTED)
    }

    @Test
    void testDurableTaskSetupInterruptionIsRetriedWithoutFailureNotification() {
        def failureStatuses = []
        def successStatuses = []
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.currentBuild = [result: null]
        script.echo = { Object message -> }
        script.sleep = { Object duration -> }
        script.infra = new Expando()
        script.infra.reportGithubStageStatus = { Object... args -> failureStatuses << args }
        script.infra.updateGithubStageStatus = { Object... args -> successStatuses << args }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        dynamatrix.failFast = true
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix
        dsbc.startCount = 1

        Method failFast = Dynamatrix.getDeclaredMethod('runParstageWithFailFast',
            Closure, DynamatrixSingleBuildConfig, String, String)
        failFast.accessible = true
        Method handler = Dynamatrix.getDeclaredMethod('handleInterruptedException',
            InterruptedException, DynamatrixSingleBuildConfig, String, String, String)
        handler.accessible = true
        int attempts = 0
        Closure parstage = {
            attempts++
            Closure cellWork = {
                if (attempts == 1) throw durableTaskSetupInterruptedException()
            }
            try {
                failFast.invoke(dynamatrix, cellWork, dsbc, 'retry-stage', '')
            } catch (InvocationTargetException wrapperException) {
                try {
                    handler.invoke(dynamatrix, wrapperException.cause, dsbc,
                        'retry-stage', '', '/images/48x48/aborted.png')
                } catch (InvocationTargetException handlerException) {
                    throw handlerException.cause
                }
            }
            dsbc.dsbcResultInterim = 'SUCCESS'
        }
        Method retry = Dynamatrix.getDeclaredMethod('runParstageWithRetry',
            Closure, DynamatrixSingleBuildConfig, String, String, String, String)
        retry.accessible = true

        retry.invoke(dynamatrix, parstage, dsbc, 'retry-stage', '', 'MATRIX_TAG=retry', 'stash')

        assertEquals(2, attempts)
        assertFalse(dynamatrix.mustAbort)
        assertEquals(0, failureStatuses.size())
        assertEquals(1, successStatuses.size())
    }

    @Test
    void testUnmatchedInterruptedExceptionIsNotClassifiedAsAgentDisconnect() {
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.echo = { Object message -> }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix
        dsbc.startCount = 1

        Method handler = Dynamatrix.getDeclaredMethod('handleInterruptedException',
            InterruptedException, DynamatrixSingleBuildConfig, String, String, String)
        handler.accessible = true
        InterruptedException exception = new InterruptedException()

        InvocationTargetException thrown = invokeHandler(handler, dynamatrix, exception,
            dsbc, 'retry-stage', '', '/images/48x48/aborted.png')

        assertSame(exception, thrown?.cause)
        assertEquals('java.lang.InterruptedException', dsbc.dsbcResultInterim)
        Map<String, Integer> counts = dynamatrix.getCountStages(false)
        assertEquals(1, counts.COMPLETED)
        assertEquals(1, counts.UNKNOWN)
    }

    @Test
    void testExplicitAbortIsPropagatedAndNotRetriedInFailFastMode() {
        def failureStatuses = []
        def script = new Expando()
        script.env = [NODE_NAME: 'unit-agent', BUILD_TAG: 'unit-build']
        script.currentBuild = [result: null]
        script.echo = { Object message -> }
        script.sleep = { Object duration -> }
        script.timeout = { Map settings, Closure body -> body.call() }
        script.infra = new Expando()
        script.infra.reportGithubStageStatus = { Object... args -> failureStatuses << args }

        Dynamatrix dynamatrix = new Dynamatrix(script)
        dynamatrix.enableDebugSysprint = false
        dynamatrix.failFast = true
        DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(script)
        dsbc.thisDynamatrix = dynamatrix
        dsbc.startCount = 1
        dsbc.stageTimeoutSettings = [time: 5, unit: 'MINUTES']

        Method failFast = Dynamatrix.getDeclaredMethod('runParstageWithFailFast',
            Closure, DynamatrixSingleBuildConfig, String, String)
        failFast.accessible = true
        Method stageTimeout = Dynamatrix.getDeclaredMethod('runParstageWithStageTimeout',
            Closure, DynamatrixSingleBuildConfig)
        stageTimeout.accessible = true
        Method handler = Dynamatrix.getDeclaredMethod('handleFlowInterruptedException',
            FlowInterruptedException, DynamatrixSingleBuildConfig, String, String)
        handler.accessible = true
        Method retry = Dynamatrix.getDeclaredMethod('runParstageWithRetry',
            Closure, DynamatrixSingleBuildConfig, String, String, String, String)
        retry.accessible = true

        FlowInterruptedException cancellation = new FlowInterruptedException(Result.ABORTED)
        int attempts = 0
        Closure parstage = {
            attempts++
            Closure cellWork = {
                try {
                    stageTimeout.invoke(dynamatrix, { throw cancellation }, dsbc)
                } catch (InvocationTargetException timeoutException) {
                    throw timeoutException.cause
                }
            }
            try {
                failFast.invoke(dynamatrix, cellWork, dsbc, 'abort-stage', '')
            } catch (InvocationTargetException wrapperException) {
                try {
                    handler.invoke(dynamatrix, wrapperException.cause, dsbc, 'abort-stage', '')
                } catch (InvocationTargetException handlerException) {
                    throw handlerException.cause
                }
            }
        }

        InvocationTargetException propagatedAbort = null
        try {
            retry.invoke(dynamatrix, parstage, dsbc, 'abort-stage', '', 'MATRIX_TAG=abort', 'stash')
        } catch (InvocationTargetException invocationException) {
            propagatedAbort = invocationException
        }

        assertSame(cancellation, propagatedAbort?.cause)
        assertEquals(1, attempts)
        assertEquals('ABORTED', dsbc.dsbcResultInterim)
        assertTrue(dynamatrix.mustAbort)
        assertEquals(1, failureStatuses.size())
    }

    private static InvocationTargetException invokeHandler(Method handler, Dynamatrix dynamatrix,
            Object... arguments) {
        try {
            handler.invoke(dynamatrix, arguments)
        } catch (InvocationTargetException invocationException) {
            return invocationException
        }
        return null
    }

    private static InterruptedException durableTaskSetupInterruptedException() {
        InterruptedException exception = new InterruptedException()
        exception.setStackTrace([
            new StackTraceElement('hudson.remoting.Request', 'call', 'Request.java', 179),
            new StackTraceElement('hudson.remoting.Channel', 'call', 'Channel.java', 1107),
            new StackTraceElement('hudson.FilePath', 'act', 'FilePath.java', 1245),
            new StackTraceElement('hudson.FilePath', 'mkdirs', 'FilePath.java', 1425),
            new StackTraceElement('org.jenkinsci.plugins.durabletask.FileMonitoringTask$FileMonitoringController',
                'setupControlDir', 'FileMonitoringTask.java', 309),
            new StackTraceElement('org.jenkinsci.plugins.durabletask.BourneShellScript',
                'launchWithCookie', 'BourneShellScript.java', 140),
            new StackTraceElement('org.jenkinsci.plugins.workflow.steps.durable_task.DurableTaskStep$Execution',
                'start', 'DurableTaskStep.java', 330)
        ] as StackTraceElement[])
        return exception
    }
}
