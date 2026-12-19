package org.nut.dynamatrix;

import com.cloudbees.groovy.cps.NonCPS;
import hudson.AbortException;
import hudson.model.Label;
import hudson.model.Result;
import hudson.plugins.git.GitException;
import hudson.remoting.RequestAbortedException;
import hudson.remoting.RemotingSystemException;
import hudson.remoting.ProxyException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.regex.*;

import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;
import org.jenkinsci.plugins.workflow.support.steps.AgentOfflineException;

import org.nut.dynamatrix.DynamatrixConfig;
import org.nut.dynamatrix.DynamatrixSingleBuildConfig;
import org.nut.dynamatrix.NodeCaps;
import org.nut.dynamatrix.NodeData;
import org.nut.dynamatrix.UtilsCStd;
import org.nut.dynamatrix.Utils;
import org.nut.dynamatrix.dynamatrixGlobalState;

/**
 * This class intends to represent one build matrix which can be used
 * to produce several "closely related" build stages re-using the same
 * set of build agents and project configurations.
 */
class Dynamatrix implements Cloneable {
    private static class ProgressState implements java.io.Serializable {
        Integer countStagesExpected = null
    }

    /**
     * Class-shared cache of the collected {@link #nodeCaps} per label
     * expression, so we only query Jenkins core once for those, even
     * if we prepare many build scenarios.
     */
    private static Map<String, NodeCaps> nodeCapsCache = [:]

    /** Track created clones for optionally-recursive summary reporting */
    private Set<Dynamatrix> knownClones = []

    /** Have some defaults, if only to have all expected fields defined */
    private DynamatrixConfig dynacfg
    /** Have some defaults, if only to have all expected fields defined */
    private DynamatrixConfig dynacfgSaved = null
    /** Have some defaults, if only to have all expected fields defined */
    private String dynamatrixGithubNotificationContextSaved = null
    /** Have some defaults, if only to have all expected fields defined */
    private def script
    /** Prepared String with identifier of this object */
    private String objectID = UUID.randomUUID().toString()
    /** Identifier shared by clones for progress reporting */
    private String progressOwnerID = null
    /** Expected stage count shared by clones in the same matrix */
    private ProgressState progressState = new ProgressState()
    /** Backing field retained for Jenkins CPS field resolution. */
    private Integer countStagesExpected = null
    /** Arbitrary comment to explain why this Dynamatrix instance was created */
    public String dynamatrixComment = null
    /** Context tag got github notifications */
    public String dynamatrixGithubNotificationContext = "slowbuild-run"
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugTrace = dynamatrixGlobalState.enableDebugTrace
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugTraceBadge = dynamatrixGlobalState.enableDebugTraceBadge
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugTraceResolver = dynamatrixGlobalState.enableDebugTraceResolver
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugTraceFailures = dynamatrixGlobalState.enableDebugTraceFailures
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugErrors = dynamatrixGlobalState.enableDebugErrors
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugMilestones = dynamatrixGlobalState.enableDebugMilestones
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugMilestonesDetails = dynamatrixGlobalState.enableDebugMilestonesDetails
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugDiscoveryProgressHighlights = dynamatrixGlobalState.enableDebugDiscoveryProgressHighlights
    /** Have some defaults, if only to have all expected fields defined */
    public boolean enableDebugSysprint = dynamatrixGlobalState.enableDebugSysprint

    private boolean reportedTooManyRestarts = false
    /** Can be changed via {@link #prepareDynamatrix()} */
    private int thresholdTooManyRestarts = 20

    /**
     * Store values populated by {@link #prepareDynamatrix} so that a further
     * {@link #generateBuild} and practical {@link #generateBuildConfigSet} calls
     * can use these quickly.
     */
    private NodeCaps nodeCaps

    /** Use Jenkins core label evaluation instead of the nodesByLabel Pipeline step. */
    public boolean useDirectNodeLabelLookup = dynamatrixGlobalState.useDirectNodeLabelLookup

    /**
     * The following Sets contain different levels of processing of data about
     * build agent capabilities proclaimed in their agent labels (via {@link #nodeCaps})
     */
    private Set effectiveAxes = []
    /**
     * The following Sets contain different levels of processing of data about
     * build agent capabilities proclaimed in their agent labels (via {@link #nodeCaps})
     */
    private Set buildLabelCombos = []
    /**
     * The following Sets contain different levels of processing of data about
     * build agent capabilities proclaimed in their agent labels (via {@link #nodeCaps})
     */
    private Set buildLabelCombosFlat = []

    /**
     * This is one useful final result, mapping strings for
     * @{code agent{label 'expr'}} clauses to arrays of label contents
     * (including "composite" labels where @{code key=value}'s are
     * persistently grouped, e.g. @{code "COMPILER=GCC GCCVER=123"},
     * and the original label set e.g. @{code "nut-builder"} used to
     * initialize the set of agents this dynamatrix is interested in).
     */
    private Map<String, Set> buildLabelsAgents = [:]

    /** If #generateBuild() is called without a returnSet parameter, what would it default to? */
    public boolean generateBuildReturnSetDefault = false

///////////////////////////////// RESULTS ACCOUNTING ///////////////////

    /**
     * Object of a last-created badge (colored box on build list pane)
     * per `objId`; primarily of interest with Badge plugin v2.x and newer.
     * Likely {@link com.jenkinsci.plugins.badge.action.AbstractBadgeAction}
     * => {@link com.jenkinsci.plugins.badge.action.BadgeAction}
     * (not formally imported in case the plugin is not loaded).
     *
     * @see #progressSummary
     * @see #updateProgressBadge()
     */
    private final static Map<String, Object> progressBadge = java.util.Collections.synchronizedMap(new HashMap<String, Object>())

    /**
     * Object of a last-created status (paragraph on build page)
     * per `objId`; primarily of interest with Badge plugin v2.x and newer.
     * Likely {@link com.jenkinsci.plugins.badge.action.AbstractBadgeAction}
     * => {@link com.jenkinsci.plugins.badge.action.BadgeSummaryAction}
     * (not formally imported in case the plugin is not loaded).
     *
     * @see #progressBadge
     * @see #createSummary()
     */
    private final static Map<String, Object> progressSummary = java.util.Collections.synchronizedMap(new HashMap<String, Object>())

    /**
     * Set upon success of new-style calls, so we can update existing
     * badge or status objects rather than delete and recreate them.
     */
    private static Boolean badgeAPIv2Works = null

    /**
     * Similar to Jenkins parallel() step's support for aborting builds if
     * a stage fails, but this implementation allows to let already running
     * stages complete. Technically depends on the limited amount of build
     * nodes, so we get build diagnostics from scenarios we have already
     * invested a node into, but would not waste much firepower after we
     * know we failed.<br/>
     * This would still block to get a node{} first, and quickly release
     * it just then as we have the {@link #mustAbort} flag raised.
     */
    public Boolean failFast = null
    /**
     * A flag which helps {@link #failFast} mode track that the current
     * build should wrap up quickly now.
     */
    public boolean mustAbort = false

    // TODO: Derive a class from Jenkins standard Result, with
    //  dynamatrix-specific values added, to simplify usage here.
    /**
     * Track the worst result of all executed dynamatrix stages.
     * @see #getWorstResult
     * @see <a href="https://javadoc.jenkins.io/hudson/model/class-use/Result.html">https://javadoc.jenkins.io/hudson/model/class-use/Result.html</a>
     * @see <a href="https://javadoc.jenkins-ci.org/hudson/model/Result.html">https://javadoc.jenkins-ci.org/hudson/model/Result.html</a>
     */
    private Result dmWorstResult = null

    /**
     * Report the worst result of all executed dynamatrix stages.
     * If recursing, {@code null} results of known clones are
     * ignored. A non-recursive value found from the current
     * {@link Dynamatrix} object may be {@code null}, however.
     *
     * @see #setWorstResult(String)
     * @see #setWorstResult(String, String)
     * @see Utils#resultFromString
     */
    public Result getWorstResult(Boolean recurse = false) {
        Result r = this.@dmWorstResult
        if (recurse && this.knownClones.size() > 0) {
            this.knownClones.each {
                Result rIt = it?.getWorstResult(recurse)
                if (rIt != null) {
                    if (r == null) {
                        r = rIt
                    } else {
                        r = r.combine(rIt)
                    }
                }
            }
        }
        return r
    }

    /**
     * We account each type of verdict in various contexts.<br/>
     * Predefine the Map so its print-out happens in same order as in
     * the {@code toString*()} methods defined in the class.
     *
     * @see #toStringStageCount
     * @see #toStringStageCountNonZero
     * @see #toStringStageCountDump
     * @see #toStringStageCountDumpNonZero
     * @see #countStagesPerNode
     */
    private static final ConcurrentHashMap<String, Integer> countStagesTemplate = [
        'STARTED': 0,
        'RESTARTED': 0,
        'COMPLETED': 0,
        'ABORTED_SAFE': 0,
        'SUCCESS': 0,
        'FAILURE': 0,
        'UNSTABLE': 0,
        'ABORTED': 0,
        'NOT_BUILT': 0
    ]

    /**
     * Count each type of verdict globally for this dynamatrix.<br/>
     *
     * Predefine the Map as a clone of {@link #countStagesTemplate},
     * so its print-out happens in same order as in
     * the {@code toString*()} methods defined in the class.
     *
     * @see #toStringStageCount
     * @see #toStringStageCountNonZero
     * @see #toStringStageCountDump
     * @see #toStringStageCountDumpNonZero
     * @see #countStagesPerNode
     */
    private ConcurrentHashMap<String, Integer> countStages

    /**
     * Count each type of verdict per NODE_NAME, so we can identify bottlenecks.<br/>
     *
     * Predefine the Map as a clone of {@link #countStagesTemplate},
     * so its print-out happens in same order as in
     * the {@code toString*()} methods defined in the class.
     *
     * @see #toStringStageCount
     * @see #toStringStageCountNonZero
     * @see #toStringStageCountDump
     * @see #toStringStageCountDumpNonZero
     * @see #countStagesPerNode
     */
    private ConcurrentHashMap<String, Map<String, Integer>> countStagesPerNode

    /**
     * Used for regular updates of reportGithubStageStatus() during the run.
     */
    public String reportPrefixCountStagesExpected = null

    /** Expected number of stages in this matrix, shared by its clones - getter. */
    public Integer getCountStagesExpected() {
        return this.progressState.countStagesExpected
    }
    /** Expected number of stages in this matrix, shared by its clones - setter. */
    public void setCountStagesExpected(Integer count) {
        this.@countStagesExpected = count
        this.progressState.countStagesExpected = count
    }

    /**
     * For each {@code stageName} (map key), track its {@link Result}
     * object value (if set by stage payload)
     */
    private ConcurrentHashMap<String, Result> trackStageResults = new ConcurrentHashMap<String, Result>()
    /** Plaintext or shortened-hash names of log files and other data saved for stage */
    private ConcurrentHashMap<String, String> trackStageLogkeys = new ConcurrentHashMap<String, String>()

    /**
     * Assign the currently tracked worst result among recently executed
     * dynamatrix stages. The verdict may not improve.
     *
     * @param k A String key, with either one of Jenkins standard
     *  {@link Result} values, or a dynamatrix state machine value:
     *  ['STARTED', 'RESTARTED', 'COMPLETED', 'ABORTED_SAFE']
     * @return  Current value of {@link #dmWorstResult} after the
     *  assignment (a {@link Result}, may be {@code null}).
     *
     * @see #getWorstResult
     * @see Utils#resultFromString
     * @see #setWorstResult(String, String)
     */
    @NonCPS
    synchronized public Result setWorstResult(String k) {
        Result r = Utils.resultFromString(k)
        if (r != null) {
            if (this.dmWorstResult == null) {
                this.dmWorstResult = r
            } else {
                this.dmWorstResult = this.dmWorstResult.combine(r)
            }
        }

        return this.dmWorstResult
    }

    /**
     * Similar to {@link #setWorstResult(String)}, but also populates
     * {@link #trackStageResults} (in this {@link Dynamatrix} object,
     * not recursively) for stage name "sn" with the verdict from "k".
     *
     * @param k A String key, with either one of Jenkins standard
     *  {@link Result} values, or a dynamatrix state machine value:
     *  ['STARTED', 'RESTARTED', 'COMPLETED', 'ABORTED_SAFE']
     * @param sn A String stage name, used as a key in the
     *  {@link #trackStageResults} map.
     * @return  Current value of verdict for the stage name after the
     *  assignment (a {@link Result}, may be {@code null}).
     *
     * @see #getWorstResult
     * @see Utils#resultFromString
     * @see #setWorstResult(String)
     */
    @NonCPS
    synchronized public Result setWorstResult(String sn, String k) {
        Result res = this.setWorstResult(k)

        if (sn != null) {
            Result r = Utils.resultFromString(k)
            if (r != null) {
                if (!this.@trackStageResults.containsKey(sn)
                ||   this.@trackStageResults[sn] == null
                ) {
                    // Code might have already saved a result by another key
                    // ("stageName" vs "stageName :: sbName") which is either
                    // a sub-set or super-set of the "sn". We want to keep
                    // the longer version to help troubleshooting.
                    String trackedSN = null
                    this.@trackStageResults.each {String tsk, Result tsr ->
                        if (tsk.startsWith(sn) || sn.startsWith(tsk)) {
                            trackedSN = tsk
                            return true
                        }
                        return false
                    }

                    if (trackedSN == null) {
                        // Really a new entry
                        this.@trackStageResults[sn] = r
                    } else {
                        // Key exists in table by another name we accept...
                        if (trackedSN.startsWith(sn)) {
                            // Table contains the longer key we want to keep - update it
                            this.@trackStageResults[trackedSN] = this.@trackStageResults[trackedSN].combine(r)
                        } else { // sn.startsWith(trackedSN)
                            // Table contains the shorter key - use it and forget it
                            this.@trackStageResults[sn] = this.@trackStageResults[trackedSN].combine(r)
                            this.@trackStageResults.remove(trackedSN)
                        }
                    }
                } else {
                    // Key exists in table
                    this.@trackStageResults[sn] = this.@trackStageResults[sn].combine(r)
                }
            }
            res = this.@trackStageResults[sn]
        }

        return res
    }

    /**
     * Save a "log key" (plaintext or shortened-hash names of log
     * files and other data saved for stage) for a "stage name".
     *
     * @see #trackStageLogkeys
     * @see #getLogKey
     */
    @NonCPS
    synchronized public void setLogKey(String sn, String lk) {
        this.@trackStageLogkeys[sn] = lk
    }

    /**
     * Return either direct hit, or startsWith (where the tail
     * would be description of the slowBuild scenario group).
     * May be null if no hit.
     *
     * @see #trackStageLogkeys
     * @see #setLogKey
     */
    @NonCPS
    synchronized public String getLogKey(String s, Boolean recurse = false) {
        Map<String, String> mapTrackStageLogkeys = this.getTrackStageLogkeys(recurse)
        if (mapTrackStageLogkeys.containsKey(s)) {
            return mapTrackStageLogkeys[s]
        }

        String k = null
        mapTrackStageLogkeys.each {String sn, String lk ->
            if (Utils.isStringNotEmpty(sn)
            &&  (sn.startsWith(s) || s.startsWith(sn))
            ) {
                k = lk
                return true
            }
            return false // continue the search
        }
        return k // may be null if no hit
    }

    /**
     * Transposes {@link #trackStageResults} contents, to map each collected
     * {@link Result} values to a {@link Set} of stage names which had this
     * verdict.
     *
     * @return
     */
    @NonCPS
    synchronized public Map<Result, Set<String>> reportStageResults(Boolean recurse = false) {
        Map<Result, Set<String>> mapres = [:]
        this.getTrackStageResults(recurse).each { String sn, Result r ->
//        this.trackStageResults.each { String sn, Result r ->
            if (!mapres.containsKey(r)) {
                mapres[r] = new HashSet<String>()
            }
            mapres[r] << sn
        }

/*
        if (recurse && this.knownClones.size() > 0) {
            this.knownClones.each {
                it.reportStageResults(true).each { Result r, Set<String> snSet->
                    if (!mapres.containsKey(r)) {
                        mapres[r] = new HashSet<String>()
                    }
                    mapres[r].addAll(snSet)
                }
            }
        }
*/

        return mapres
    }

    /** @see #countStagesIncrement(String, String) */
    //@NonCPS
    synchronized public Integer countStagesIncrement(Result r, String sn = null) {
        return this.countStagesIncrement(r?.toString(), sn)
    }

    /**
     * Count each type of verdict (including Jenkins standard
     * {@link Result} values, and dynamatrix state machine values)
     * represented by "k" for a stage name "sn". Also sets the
     * known worst verdict for the dynamatrix overall, and the
     * tracked verdict for that stage name.
     *
     * @see #countStagesIncrement(Result, String)
     * @see #setWorstResult(String, String)
     * @see #countStages
     */
    //@NonCPS
    synchronized public Integer countStagesIncrement(String k, String sn = null) {
        if (this.shouldDebugTrace())
            this.script?.echo "countStagesIncrement(" + (k == null ? "<null>" : "'${k}'") + ", '${sn}')" +
                " in Dynamatrix@${this.objectID}" +
                (this.dynamatrixComment == null ? "" : " with comment: ${this.dynamatrixComment}")

        Integer res = this.countStagesIncrementSync(k, sn)

        if (this.shouldDebugTrace())
            this.script?.echo "countStagesIncrement(${k}, ...) in Dynamatrix@${this.objectID} " +
                "got up to: ${this.@countStages[k]}; current worst result is: ${this.getWorstResult(false)?.toString()}"
        return res
    }

    /** @see #countStagesIncrement */
    @NonCPS
    private Integer countStagesIncrementSync(String k, String sn = null) {
        synchronized(Dynamatrix.class) {
            if (k == null)
                k = 'UNKNOWN'
            this.setWorstResult(sn, k)
            if (this.@countStages.containsKey(k) && this.@countStages[k] >= 0) {
                this.@countStages[k] += 1
            } else {
                this.@countStages[k] = 1
            }

            // NOTE: For troubleshooting, string value "null" is fair game
            String NODE_NAME = "${this.script?.env?.NODE_NAME}"
            if (NODE_NAME) {
                if (!(this.@countStagesPerNode.containsKey(NODE_NAME))) {
                    // Replicate countStagesTemplate to have the common
                    // baseline set and order of reported values
                    // Avoid java.lang.CloneNotSupportedException: java.util.concurrent.ConcurrentHashMap
                    // Groovy and Java should support it, but...
                    this.@countStagesPerNode[NODE_NAME] = new ConcurrentHashMap<String, Integer>()
                    this.@countStagesPerNode[NODE_NAME].putAll(countStagesTemplate)
                }
                if (this.@countStagesPerNode[NODE_NAME].containsKey(k)
                 && this.@countStagesPerNode[NODE_NAME][k] >= 0
                ) {
                    this.@countStagesPerNode[NODE_NAME][k] += 1
                } else {
                    this.@countStagesPerNode[NODE_NAME][k] = 1
                }
            }

            return this.@countStages[k]
        }
    }

    /** Reporting the accounted values:
     * We started the stage (maybe more than once) */
    public Integer countStagesStarted(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.STARTED) + Utils.intNullZero(mapCountStages?.RESTARTED)
    }

    /** Reporting the accounted values:
     * We restarted the stage */
    public Integer countStagesRestarted(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.RESTARTED)
    }

    /** Reporting the accounted values:
     * We know we finished the stage, successfully or with "fex" exception caught */
    public Integer countStagesCompleted(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.COMPLETED)
    }

    /** Reporting the accounted values:
     * We canceled the stage before start of actual work
     * (due to {@link #mustAbort}, after getting a node
     * to execute our logic on)
     */
    public Integer countStagesAbortedSafe(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.ABORTED_SAFE)
    }

    /** Reporting the accounted values:
     * We know we finished the stage with some final verdict, no further work is expected*/
    public Integer countStagesFinished(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.FINISHED)
    }

    /** Reporting the accounted values: Standard Jenkins build results */
    public Integer countStagesFinishedOK(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.SUCCESS)
    }

    /** Reporting the accounted values: Standard Jenkins build results */
    public Integer countStagesFinishedFailure(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.FAILURE)
    }

    /** Reporting the accounted values: Standard Jenkins build results */
    public Integer countStagesFinishedFailureAllowed(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.UNSTABLE)
    }

    /** Reporting the accounted values: Standard Jenkins build results */
    public Integer countStagesAborted(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.ABORTED)
    }

    /** Reporting the accounted values: Standard Jenkins build results */
    public Integer countStagesAbortedNotBuilt(Boolean recurse = false, Map<String, Integer> cachedMap = null) {
        Map<String, Integer> mapCountStages = cachedMap ?: this.getCountStages(recurse)
        return Utils.intNullZero(mapCountStages?.NOT_BUILT)
    }

    /**
     * Roll a new text entry in the build overview page.<br/>
     * Note that with current badge plugin releases,
     * we can't later remove or replace this entry,
     * like we can with {@link #updateProgressBadge}
     * for "yellow boxes".
     */
    // Must be CPS - calls pipeline script steps; this
    // precludes use of at least synchronized{} blocks
    Boolean createSummary(String txt, String icon = 'info.gif', String objId = null) {
        Boolean res = null

        if (this.script && Utils.isStringNotEmpty(txt)) {
            String txtSummaryId = "Build-progress-summary@" + (objId == null ? this.objectID : objId)
            try {
                try {
                    // Badge API v2.x
                    // TOTHINK: Use ioicons not images URI (e.g. "info" argument
                    // processed into URI or ioicon ID in different code paths)?
                    if (badgeAPIv2Works && progressSummary.get(txtSummaryId) != null) {
                        if (this.shouldDebugTraceBadge())
                            this.script.echo "[DEBUG] createSummary(): try to update existing summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works}) with text: ${txt} (was: ${progressSummary?.txtSummaryId?.getText()})"
                        progressSummary[txtSummaryId].setText(txt)
                    } else {
                        if (this.shouldDebugTraceBadge())
                            this.script.echo "[DEBUG] createSummary(): try to create new summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works}) with text: ${txt}"
                        progressSummary[txtSummaryId] = this.script.addSummary(icon: icon, text: txt, id: txtSummaryId)
                        // Did not throw? Good!
                        if (badgeAPIv2Works == null)
                            badgeAPIv2Works = true
                    }
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] createSummary(): summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works}) created or updated with text: ${progressSummary[txtSummaryId].getText()}"
                } catch (Throwable olderBadge) {
                    if (this.shouldDebugTraceBadge()) {
                        this.script.echo("[DEBUG] createSummary(): FAILED due to older API? " + olderBadge.toString())
                        this.script.echo "[DEBUG] createSummary(): try to create new summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works}) with Badge APIv1 and text: ${txt}"
                    }
                    // Older Badge API
                    progressSummary[txtSummaryId] = this.script.createSummary(icon: icon, text: txt, id: txtSummaryId)
                    if (badgeAPIv2Works == null)
                        badgeAPIv2Works = false
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] createSummary(): summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works}) created with text: ${progressSummary[txtSummaryId].getText()}"
                }
                if (res == null) res = true
            } catch (Throwable t) {
                //this.script.echo "WARNING: Tried to createSummary() for 'Build-progress-summary@${this.objectID}', but failed to; are the Groovy Postbuild plugin and jenkins-badge-plugin installed?"
                this.script.echo "WARNING: Tried to createSummary() for '${txtSummaryId}', but failed to; is the jenkins-badge-plugin installed?"
                if (this.shouldDebugTrace() || this.shouldDebugTraceBadge()) {
                    this.script.echo (t.toString())
                }
                res = false
                progressSummary[txtSummaryId] = null
            }

            if (this.shouldDebugTraceBadge()) {
                this.script.echo("[DEBUG] createSummary(): Known summaries: ${progressSummary}")
            }
        }

        return res
    }

    /** Pretty string like {@code "quick test"} (if
     *  {@link #dynamatrixGithubNotificationContext}
     *  contains {@code "quickbuild-run"},
     *  or {@code "slow build"} otherwise. */
    String getBuildTypeFromGHNContext() {
        return (this.dynamatrixGithubNotificationContext ==~ /.*quickbuild-run.*/) ? "quick test" : "slow build"
    }

    /**
     * Roll a text entry in the "yellow boxes" of the left column (job build
     * current+history list) in the classic Jenkins user interface - page for
     * a job definition overview.<br/>
     *
     * This method populates the "yellow box" (identified by the
     * {@link #progressOwnerID}, shared with internal clones of this
     * matrix, or if it is {@code null} -- by its {@link #objectID})
     * with {@link #countStages} summarized by one of the {@code toString*()}
     * methods defined in this class (depending on which of them produces
     * non-trivial output).<br/>
     *
     * Note that with current badge plugin releases, we can usually remove or
     * replace these entries (with rare mis-fires), unlike what we can manage
     * with {@link #createSummary} for build overview page. Also unlike that
     * method, this one does not accept arbitrary text and other metadata
     * arguments.<br/>
     *
     * @see #toStringStageCount
     * @see #toStringStageCountNonZero
     * @see #toStringStageCountDump
     * @see #toStringStageCountDumpNonZero
     */
    // Must be CPS - calls pipeline script steps; this
    // precludes use of at least synchronized{} blocks
    synchronized
    Boolean updateProgressBadge(Boolean removeOnly = false, Boolean recurse = false, Boolean updateStatusPage = true, Boolean forceFinished = false) {
        if (!this.script)
            return null

        String progressID = this.progressOwnerID ?: this.objectID
        String txtBadgeId = "Build-progress-badge@" + progressID

        try {
            if (!badgeAPIv2Works || removeOnly) {
                if (this.shouldDebugTraceBadge())
                    this.script.echo "[DEBUG] updateProgressBadge(): try to remove badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works} removeOnly:${removeOnly})"
                this.script.removeBadges(id: txtBadgeId)
                progressBadge[txtBadgeId] = null
            } else {
                if (this.shouldDebugTraceBadge())
                    this.script.echo "[DEBUG] updateProgressBadge(): DO NOT try to remove badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works} removeOnly:${removeOnly})"
            }
            //this.script.reportBuildCause()
        } catch (Throwable tOK) { // ok if missing
            this.script.echo "WARNING: Tried to removeBadges() for '${txtBadgeId}', but failed to; are the Groovy Postbuild plugin and jenkins-badge-plugin installed?"
            if (this.shouldDebugTrace() || this.shouldDebugTraceBadge()) {
                this.script.echo (tOK.toString())
            }
        }

        // Before Badge 2.x, it seems there was only removeBadges() and we
        // could not "remove" a summary entry, despite what the docs said.
        // At least with Badge API v2.x, a removeSummaries() method is offered.
        // Hope we can eventually *change* a summary wherever it is in the page.
/*
        if (updateStatusPage) {
            String txtSummaryId = "Build-progress-summary@" + this.objectID
            try {
                if (!badgeAPIv2Works || removeOnly) {
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] updateProgressBadge(): try to remove summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works} removeOnly:${removeOnly})"
                    this.script.removeSummaries(id: txtSummaryId)
                    progressSummary[txtSummaryId] = null
                } else {
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] updateProgressBadge(): DO NOT try to remove summary '${txtSummaryId}' (badgeAPIv2Works:${badgeAPIv2Works} removeOnly:${removeOnly})"
                }
                //this.script.reportBuildCause()
            } catch (Throwable tOK) { // ok if missing
                this.script.echo "WARNING: Tried to removeSummaries() for '${txtSummaryId}', but failed to; are the Groovy Postbuild plugin and jenkins-badge-plugin installed?"
                if (this.shouldDebugTrace() || this.shouldDebugTraceBadge()) {
                    this.script.echo (t.toString())
                }
            }
        }
*/

        if (removeOnly) {
            if (this.shouldDebugTraceBadge())
                this.script.echo ("[DEBUG] updateProgressBadge(): called only to remove badges") // and statuses
            return true
        }

        // Stage finished, update the rolling progress via GPBP steps (with id)
        String txt = "Build in progress"

        // Detect overall builds no longer in progress (completed with some final verdict)
        Map<String, Integer> mapCountStages = this.getCountStages(recurse)
        if (forceFinished || (
            (mapCountStages.getAt('STARTED')?:0) == (mapCountStages.getAt('FINISHED')?:0)
        && ( (mapCountStages.getAt('STARTED')?:0) + (mapCountStages.getAt('RESTARTED')?:0) == (mapCountStages.getAt('COMPLETED')?:0) )
        && ( (mapCountStages.getAt('FINISHED')?:0) >= (this.getCountStagesExpected()?:0))
        )) {
            txt = "Build completed"
        }

        if (this.getCountStagesExpected() > 0) {
            txt += " (planned:${this.getCountStagesExpected()})"
        }
        String strCount = this.toStringStageCountBestEffort(recurse)
        if (strCount in [null, "null", "", "{}", "[]", "[:]"]) {
            txt += ": No work started yet"
        } else {
            txt += ": " + strCount
        }
        if (this.shouldDebugTrace() || this.shouldDebugTraceBadge())
            txt +=
                " in Dynamatrix@${this.objectID}" +
                (this.dynamatrixComment == null ? "" : " with comment: ${this.dynamatrixComment}")

        Boolean res = null
        try {
            // Note: not "addInfoBadge()" which is rolled-up and small (no text except when hovered)
            // Update: although this seems to have same effect, not that of addShortText (that has no "id")
            // Update2: checking with a "null" icon if that would work as addShortText in effect (seems so by build.xml markup)
            if (!badgeAPIv2Works) {
                try {
                    // Retry removal in case another parallel branch already
                    // added its message while we were preparing the string
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] updateProgressBadge(): try to remove badge '${txtBadgeId}' before publication (badgeAPIv2Works:${badgeAPIv2Works})"
                    this.script.removeBadges(id: txtBadgeId)
                    progressBadge[txtBadgeId] = null
                    //this.script.reportBuildCause()
                } catch (Throwable ignore) {} // ok if missing
            }

            try {
                // Badge v2.x API, with style
                if (badgeAPIv2Works && progressBadge.get(txtBadgeId) != null) {
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] updateProgressBadge(): try to update existing badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works}) with text: ${txt} (was: ${progressBadge?.txtBadgeId?.getText()})"
                    progressBadge[txtBadgeId].setText(txt)
                } else {
                    if (this.shouldDebugTraceBadge())
                        this.script.echo "[DEBUG] updateProgressBadge(): try to create new badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works}) with Badge APIv2 and text: ${txt}"
                    progressBadge[txtBadgeId] = this.script.addBadge(icon: null, text: txt, id: txtBadgeId,
                        cssClass: "badge-jenkins-dynamatrix-Baseline badge-jenkins-dynamatrix-BuildProgressBadge"
                    )
                    // Did not throw? Good!
                    if (badgeAPIv2Works == null)
                        badgeAPIv2Works = true
                }
                if (this.shouldDebugTraceBadge())
                    this.script.echo "[DEBUG] updateProgressBadge(): badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works}) created or updated with text: ${progressBadge[txtBadgeId].getText()}"
            } catch (Throwable olderBadge) {
                // Retry without style
                if (this.shouldDebugTraceBadge()) {
                    this.script?.echo("[DEBUG] updateProgressBadge(): Failed due to old API? " + olderBadge.toString())
                    this.script.echo "[DEBUG] updateProgressBadge(): try to create badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works}) with Badge APIv1 and text: ${txt}"
                }

                progressBadge[txtBadgeId] = this.script.addBadge(icon: null, text: txt, id: txtBadgeId)
                if (badgeAPIv2Works == null)
                    badgeAPIv2Works = false

                if (this.shouldDebugTraceBadge())
                    this.script.echo "[DEBUG] updateProgressBadge(): badge '${txtBadgeId}' (badgeAPIv2Works:${badgeAPIv2Works}) created with text: ${progressBadge[txtBadgeId].getText()}"
            }
            res = true
        } catch (Throwable t) {
            this.script.echo "WARNING: Tried to addBadge() for '${txtBadgeId}', but failed to; are the Groovy Postbuild plugin and jenkins-badge-plugin installed?"
            if (this.shouldDebugTrace() || this.shouldDebugTraceBadge()) {
                this.script.echo (t.toString())
            }
            res = false
            progressBadge[txtBadgeId] = null
        }
        if (this.shouldDebugTraceBadge())
            this.script.echo ("[DEBUG] updateProgressBadge(): Known badges: ${progressBadge}")

        if (!this.reportedTooManyRestarts && (countStages.get('RESTARTED') ?: 0) > this.thresholdTooManyRestarts) {
            this.reportedTooManyRestarts = true
            try {
                // Can depend on plugins not available at this Jenkins
                // instance, e.g. instant-messaging and IRC plugins
                def msgAlert = "Too many RESTARTED cells (more than ${this.thresholdTooManyRestarts}), is some CI agent broken?"
                txt += "<br/>${msgAlert}"
                if (Utils.isClosure(this.dynacfg?.notifyHandlerAlert)) {
                    this.dynacfg.notifyHandlerAlert.call(msgAlert)
                }
            } catch (Throwable t) {
                this.script?.echo "WARNING: Tried to notify about too many restarts by user-provided method, and failed to"
                if (dynamatrixGlobalState.enableDebugTrace || this.shouldDebugTrace() || this.shouldDebugTraceBadge())
                    this.script?.echo t.toString()
            }
        }

        if (updateStatusPage && (badgeAPIv2Works ||
            (progressID == this.objectID && txt.startsWith("Build completed")))) {
            try {
                if (countStagesPerNode.size() > 0)
                    txt += "<br/>Non-zero stats per build node:<br/><pre>${this.toStringStageCountPerNodeDumpNonZero(true, true)}</pre>"
                if (Utils.isStringNotEmpty(this.dynamatrixGithubNotificationContext))
                    txt = "[${this.dynamatrixGithubNotificationContext}] ${txt}"
                def resSummary = this.createSummary(txt, 'info.gif', progressID)
                if (res == null || resSummary == false)
                    res = resSummary
            } catch (Throwable t) {
                this.script?.echo "WARNING: Tried to create or update summary on the build page, and failed to"
                if (dynamatrixGlobalState.enableDebugTrace || this.shouldDebugTrace() || this.shouldDebugTraceBadge())
                    this.script?.echo t.toString()
            }
        }

        return res
    }

////////////////////////// END OF RESULTS ACCOUNTING ///////////////////

    public Dynamatrix(Object script, String dynamatrixComment = null) {
        this(script, null, dynamatrixComment)
    }

    public Dynamatrix(Object script, NodeCaps nodeCaps, String dynamatrixComment = null) {
        this.script = script
        this.nodeCaps = nodeCaps

        // Avoid java.lang.CloneNotSupportedException: java.util.concurrent.ConcurrentHashMap
        // Groovy and Java should support it, but...
        this.@countStages = new ConcurrentHashMap<String, Integer>()
        this.@countStagesPerNode = new ConcurrentHashMap<String, Map<String, Integer>>()

        this.dynamatrixComment = dynamatrixComment
        this.dynacfg = new DynamatrixConfig(script)

        this.enableDebugTrace = dynamatrixGlobalState.enableDebugTrace
        this.enableDebugTraceBadge = dynamatrixGlobalState.enableDebugTraceBadge
        this.enableDebugTraceResolver = dynamatrixGlobalState.enableDebugTraceResolver
        this.enableDebugTraceFailures = dynamatrixGlobalState.enableDebugTraceFailures
        this.enableDebugErrors = dynamatrixGlobalState.enableDebugErrors
        this.enableDebugMilestones = dynamatrixGlobalState.enableDebugMilestones
        this.enableDebugMilestonesDetails = dynamatrixGlobalState.enableDebugMilestonesDetails
        this.enableDebugDiscoveryProgressHighlights = dynamatrixGlobalState.enableDebugDiscoveryProgressHighlights
        this.enableDebugSysprint = dynamatrixGlobalState.enableDebugSysprint

        this.useDirectNodeLabelLookup = dynamatrixGlobalState.useDirectNodeLabelLookup

        if (this.shouldDebugTrace()) {
            StringWriter stackTrace = new StringWriter()
            (new Exception()).printStackTrace(new PrintWriter(stackTrace))
            script.echo "Creating new Dynamatrix@${this.objectID}" +
                    (this.dynamatrixComment == null ? "" : ": ${this.dynamatrixComment}") +
                    " at (via dummy Exception for tracing, do not worry): " +
                    stackTrace.toString()
        }
    }

    public boolean canEqual(Object other) {
        return other instanceof Dynamatrix
    }

    @Override
    public Dynamatrix clone() throws CloneNotSupportedException {
        Dynamatrix ret = this.shallowClone()
        ret.objectID = UUID.randomUUID().toString()
        ret.progressOwnerID = this.progressOwnerID ?: this.objectID
        ret.knownClones = []
        this.resetCloneTrackingState(ret)
        this.knownClones << ret
        ret.dynamatrixComment = "Clone of Dynamatrix@${this.objectID}" +
                (ret.dynamatrixComment == null ? "" : ": ${ret.dynamatrixComment}")

        if (this.shouldDebugTrace()) {
            StringWriter stackTrace = new StringWriter()
            (new Exception()).printStackTrace(new PrintWriter(stackTrace))
            script.echo "Creating new Dynamatrix@${this.objectID} CLONE: ${this.dynamatrixComment}" +
                    " at (via dummy Exception for tracing, do not worry): " +
                    stackTrace.toString()
        }

        return ret
    }

    public Dynamatrix clone(String dynamatrixComment, Boolean rememberMe = false) throws CloneNotSupportedException {
        Dynamatrix ret = this.shallowClone()
        ret.objectID = UUID.randomUUID().toString()
        ret.progressOwnerID = this.progressOwnerID ?: this.objectID
        ret.dynamatrixComment = dynamatrixComment
        ret.knownClones = []
        if (rememberMe) {
            this.resetCloneTrackingState(ret)
            this.knownClones << ret
        }

        if (this.shouldDebugTrace()) {
            StringWriter stackTrace = new StringWriter()
            (new Exception()).printStackTrace(new PrintWriter(stackTrace))
            script.echo "Creating new Dynamatrix@${this.objectID} CLONE" +
                    (this.dynamatrixComment == null ? "" : ": ${this.dynamatrixComment}") +
                    " at (via dummy Exception for tracing, do not worry): " +
                    stackTrace.toString()
        }

        return ret
    }

    @groovy.transform.CompileStatic
    private Dynamatrix shallowClone() throws CloneNotSupportedException {
        return (Dynamatrix) super.clone()
    }

    private void resetCloneTrackingState(Dynamatrix clone) {
        clone.@dmWorstResult = null
        clone.@countStages = new ConcurrentHashMap<String, Integer>()
        clone.@countStagesPerNode = new ConcurrentHashMap<String, Map<String, Integer>>()
        clone.@trackStageResults = new ConcurrentHashMap<String, Result>()
        clone.@trackStageLogkeys = new ConcurrentHashMap<String, String>()
        clone.@reportedTooManyRestarts = false
    }

    /** Clone current {@link #dynacfg} into {@link #dynacfgSaved}.
     * @see #restoreDynacfg
     */
    public boolean saveDynacfg() {
        this.dynacfgSaved = null // GC
        this.dynacfgSaved = this.dynacfg.clone()
        this.dynamatrixGithubNotificationContextSaved = this.dynamatrixGithubNotificationContext
        return true
    }

    /** Clone back current {@link #dynacfgSaved} (if not null)
     * into {@link #dynacfg}.
     * @see #saveDynacfg
     */
    public boolean restoreDynacfg() {
        if (this.dynacfgSaved != null) {
            this.dynacfg = null // GC
            this.dynacfg = this.dynacfgSaved.clone()
            this.dynamatrixGithubNotificationContext = this.dynamatrixGithubNotificationContextSaved
            return true
        }
        return false
    }

    /**
     * Report amounts of stages which have certain verdicts
     * (best-effort), for reporting. Use one of our algorithms
     * until something succeeds. Always returns a String (maybe
     * with an error message that it could not retrieve interesting
     * info).
     */
    public String toStringStageCountBestEffort(Boolean recurse = false) {
        String txtCounts = null
        try {
            txtCounts = this.toStringStageCountNonZero(recurse)
            if ("[:]".equals(txtCounts)) txtCounts = null
            if (!(Utils.isStringNotEmpty(txtCounts))) {
                txtCounts = this.toStringStageCountDumpNonZero(recurse)
                if ("[:]".equals(txtCounts)) txtCounts = null
            }
            if (!(Utils.isStringNotEmpty(txtCounts))) {
                txtCounts = this.toStringStageCountDump(recurse)
                if ("[:]".equals(txtCounts)) txtCounts = null
            }
            if (!(Utils.isStringNotEmpty(txtCounts))) {
                txtCounts = this.toStringStageCount(recurse)
                if ("[:]".equals(txtCounts)) txtCounts = null
            }
        } catch (Throwable ignored) {
            // no-op
        }
        if (txtCounts == null)
            txtCounts = "Failed to account specific stage results"

        return txtCounts
    }

    /**
     * Report amounts of stages which have certain verdicts,
     * zero or not, in layman wording.
     */
    public String toStringStageCount(Boolean recurse = false) {
        // Optimize by caching getCountStages() output:
        Map<String, Integer> mapCountStages = this.getCountStages(recurse)

        // Keep this first, so truncated GitHub Checks reports are
        // still useful to see how far the end of job remains:
        //   Running 346 'slow build' dynamatrix stages: Finished:345 Started:352 (of which Restarted:6) Completed:351 FinishedOK:344 FinishedFailure:1
        return "countStagesFinished:${countStagesFinished(recurse, mapCountStages)} " +
            "countStagesStarted:${countStagesStarted(recurse, mapCountStages)} " +
            "(of which countStagesRestarted:${countStagesRestarted(recurse, mapCountStages)}) " +
            "countStagesCompleted:${countStagesCompleted(recurse, mapCountStages)} " +
            "countStagesAbortedSafe:${countStagesAbortedSafe(recurse, mapCountStages)} " +
            "countStagesFinishedOK:${countStagesFinishedOK(recurse, mapCountStages)} " +
            "countStagesFinishedFailure:${countStagesFinishedFailure(recurse, mapCountStages)} " +
            "countStagesFinishedFailureAllowed:${countStagesFinishedFailureAllowed(recurse, mapCountStages)} " +
            "countStagesAborted:${countStagesAborted(recurse, mapCountStages)} " +
            "countStagesAbortedNotBuilt:${countStagesAbortedNotBuilt(recurse, mapCountStages)}"
    }

    /**
     * Report amounts of stages which have certain verdicts,
     * greater than zero, in layman wording.
     */
    public String toStringStageCountNonZero(Boolean recurse = false) {
        String s = ""
        Integer i

        // Optimize by caching getCountStages() output:
        Map<String, Integer> mapCountStages = this.getCountStages(recurse)

        // Keep this first, so truncated GitHub Checks reports are
        // still useful to see how far the end of job remains:
        //   Running 346 'slow build' dynamatrix stages: Finished:345 Started:352 (of which Restarted:6) Completed:351 FinishedOK:344 FinishedFailure:1
        if ( (i = countStagesFinished(recurse, mapCountStages)) > 0)
            s += "countStagesFinished:${i} "

        if ( (i = countStagesStarted(recurse, mapCountStages)) > 0)
            s += "countStagesStarted:${i} "

        if ( (i = countStagesRestarted(recurse, mapCountStages)) > 0)
            s += "(of which countStagesRestarted:${i}) "

        if ( (i = countStagesCompleted(recurse, mapCountStages)) > 0)
            s += "countStagesCompleted:${i} "

        if ( (i = countStagesAbortedSafe(recurse, mapCountStages)) > 0)
            s += "countStagesAbortedSafe:${i} "

        if ( (i = countStagesFinishedOK(recurse, mapCountStages)) > 0)
            s += "countStagesFinishedOK:${i} "

        if ( (i = countStagesFinishedFailure(recurse, mapCountStages)) > 0)
            s += "countStagesFinishedFailure:${i} "

        if ( (i = countStagesFinishedFailureAllowed(recurse, mapCountStages)) > 0)
            s += "countStagesFinishedFailureAllowed:${i} "

        if ( (i = countStagesAborted(recurse, mapCountStages)) > 0)
            s += "countStagesAborted:${i} "

        if ( (i = countStagesAbortedNotBuilt(recurse, mapCountStages)) > 0)
            s += "countStagesAbortedNotBuilt:${i} "

        return s.trim()
    }

    /**
     * Report amounts of stages which have certain verdicts,
     * greater than zero, in debug-friendly wording (using
     * key names from {@link #countStages} map).
     */
    public String toStringStageCountDumpNonZero(Boolean recurse = false) {
        Map<String, Integer> m = [:]
        this.getCountStages(recurse).each {String k, Integer v ->
            if (v > 0) m[k] = v
        }
        return m.toString()
    }

    /**
     * Report amounts of stages per NODE_NAME which have certain verdicts,
     * greater than zero, in debug-friendly wording (using
     * key names from {@link #countStagesPerNode} map and its sub-maps similar
     * to {@link #countStages} map).
     */
    public String toStringStageCountPerNodeDumpNonZero(Boolean recurse = false, Boolean linePerNode = false) {
        Map<String, Map<String, Integer>> m = [:]
        this.getCountStagesPerNode(recurse).each {String node, Map<String, Integer> map ->
            if (map.size() > 0) {
                m[node] = new HashMap<String, Integer>()
                map.each { String k, Integer v ->
                    if (v > 0) m[node][k] = v
                }
            }
        }

        if (linePerNode) {
            StringBuilder s = new StringBuilder()
            m.each { String node, Map<String, Integer> map ->
                if (!s.isEmpty())
                    s.append(",\n")

                if (map.STARTED == map.COMPLETED)
                    s.append(" ")
                else
                    s.append("*")

                if (map.SUCCESS == map.COMPLETED)
                    s.append(" ")
                else
                    s.append("!")

                s.append("  \"${node}\": ${map}")
            }
            return "[\n${s}\n]"
        } else {
            return m.toString()
        }
    }

    /**
     * Returns a clone of current {@link #countStages} map contents
     * (always returns a non-null, but possibly empty, map).
     * If {@code recursive} mode is enabled, also add info from clones
     * made from this {@link Dynamatrix} object.<br/>
     *
     * Compared to ordering in {@link #countStagesTemplate}, this map
     * prepends an entry for 'FINISHED' scenarios (sum of counts for
     * ['SUCCESS', 'FAILURE', 'UNSTABLE', 'ABORTED', 'NOT_BUILT',
     * 'ABORTED_SAFE'] results).
     */
    @NonCPS
    synchronized public Map<String, Integer> getCountStages(Boolean recurse = false) {
        // Avoid java.lang.CloneNotSupportedException: java.util.concurrent.ConcurrentHashMap
        // Groovy and Java should support it, but...
        Map<String, Integer> mapres = new ConcurrentHashMap<String, Integer>()
        if (Utils.isMapNotEmpty(this.@countStages))
            mapres.putAll(this.@countStages)

        if (recurse && this.knownClones.size() > 0) {
            this.knownClones.each {
                it.getCountStages(true).each { String s, Integer c ->
                    if (mapres.containsKey(s)) {
                        mapres[s] += c
                    } else {
                        mapres[s] = c
                    }
                }
            }
        }

        // Detect overall builds no longer in progress (completed with some final verdict)
        Integer countStagesFinished = 0
        ['SUCCESS', 'FAILURE', 'UNSTABLE', 'ABORTED', 'NOT_BUILT', 'ABORTED_SAFE'].each {
            countStagesFinished += mapres.getAt(it) ?: 0
        }

        return ['FINISHED': countStagesFinished,] + mapres
    }

    /**
     * Returns a clone of current {@link #countStagesPerNode} map contents
     * (always returns a non-null, but possibly empty, map).
     * If {@code recursive} mode is enabled, also add info from clones
     * made from this {@link Dynamatrix} object.<br/>
     *
     * NOTE: Currently does not include a 'FINISHED' entry like the
     * overall {@link #getCountStages} does.
     */
    @NonCPS
    synchronized public Map<String, Map<String, Integer>> getCountStagesPerNode(Boolean recurse = false) {
        // Avoid java.lang.CloneNotSupportedException: java.util.concurrent.ConcurrentHashMap
        // Groovy and Java should support it, but...
        Map<String, Map<String, Integer>> mapres = new ConcurrentHashMap<String, Map<String, Integer>>()
        if (Utils.isMapNotEmpty(this.@countStagesPerNode)) {
            this.@countStagesPerNode.each { String node, Map map ->
                mapres[node] = new ConcurrentHashMap<String, Integer>()
                mapres[node].putAll(map)
            }
        }

        if (recurse && this.knownClones.size() > 0) {
            this.knownClones.each {
                it.getCountStagesPerNode(true).each { String node, Map map ->
                    if (mapres.containsKey(node)) {
                        map.each { String s, Integer c ->
                            if (mapres[node].containsKey(s)) {
                                mapres[node][s] += c
                            } else {
                                mapres[node][s] = c
                            }
                        }
                    } else {
                        mapres[node] = new ConcurrentHashMap<String, Integer>()
                        mapres[node].putAll(map)
                    }
                }
            }
        }

        // TOTHINK: account 'FINISHED' builds per node?
        return mapres
    }

    /**
     * Returns a clone of current {@link #trackStageLogkeys} map contents.
     * If {@code recursive} mode is enabled, also add info from clones
     * made from this {@link Dynamatrix} object.
     */
    @NonCPS
    synchronized public Map<String, String> getTrackStageLogkeys(Boolean recurse = false) {
        // Avoid java.lang.CloneNotSupportedException: java.util.concurrent.ConcurrentHashMap
        // Groovy and Java should support it, but...
        Map<String, String> mapres = new ConcurrentHashMap<String, String>()
        if (Utils.isMapNotEmpty(this.@trackStageLogkeys))
            mapres.putAll(this.@trackStageLogkeys)

        if (recurse && this.knownClones.size() > 0) {
            this.knownClones.each {
                it.getTrackStageLogkeys(true).each { String sn, String lk ->
                    if (mapres.containsKey(sn)) {
                        mapres[sn + " from clone Dynamatrix@${it.objectID}"] += lk
                    } else {
                        mapres[sn] = lk
                    }
                }
            }
        }

        return mapres
    }

    /**
     * Returns a clone of current {@link #trackStageResults} map contents.
     * If {@code recursive} mode is enabled, also add info from clones
     * made from this {@link Dynamatrix} object.
     */
    @NonCPS
    synchronized public Map<String, Result> getTrackStageResults(Boolean recurse = false) {
        // Avoid java.lang.CloneNotSupportedException: java.util.concurrent.ConcurrentHashMap
        // Groovy and Java should support it, but...
        Map<String, Result> mapres = new ConcurrentHashMap<String, Result>()
        if (Utils.isMapNotEmpty(this.@trackStageResults))
            mapres.putAll(this.@trackStageResults)

        if (recurse && this.knownClones.size() > 0) {
            this.knownClones.each {
                it.getTrackStageResults(true).each { String s, Result r ->
                    if (mapres.containsKey(s)) {
                        mapres[s + " from clone Dynamatrix@${it.objectID}"] = r
                    } else {
                        mapres[s] = r
                    }
                }
            }
        }

        return mapres
    }

    /** Returns stringification of current {@link #countStages} map contents. */
    public String toStringStageCountDump(Boolean recurse = false) {
        if (recurse) {
            return this.getCountStages(recurse).toString()
        } else {
            return this.@countStages?.toString()
        }
    }

    /** Returns stringification of current {@link #countStagesPerNode} map contents. */
    public String toStringStageCountPerNodeDump(Boolean recurse = false) {
        if (recurse) {
            return this.getCountStagesPerNode(recurse).toString()
        } else {
            return this.@countStagesPerNode?.toString()
        }
    }

    /**
     * Returns cached {@link NodeCaps} from {@link #nodeCapsCache}
     * for the specified "labelExpr".
     * @param labelExpr Jenkins node matching labels expression
     * @return  A cached or new {@link NodeCaps} value
     */
    public NodeCaps getNodeCaps(String labelExpr = null) {
        if (labelExpr == null) {
            labelExpr = ""
        } else {
            labelExpr = labelExpr.trim()
        }

        if (!nodeCapsCache.containsKey(labelExpr)) {
            nodeCapsCache[labelExpr] = new NodeCaps(this, dynacfg.commonLabelExpr, dynamatrixGlobalState.enableDebugTrace, dynamatrixGlobalState.enableDebugErrors, dynamatrixGlobalState.enableDebugTraceResolver)
        }

        return nodeCapsCache[labelExpr]
    }

    @NonCPS
    public boolean shouldDebugTrace() {
        return (this.enableDebugTrace && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugTraceBadge() {
        return (this.enableDebugTraceBadge && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugTraceResolver() {
        return (this.enableDebugTraceResolver && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugTraceFailures() {
        return (this.enableDebugTraceFailures && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugErrors() {
        return ( (this.enableDebugErrors || this.enableDebugTraceFailures || this.enableDebugTrace) && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugMilestones() {
        return ( (this.enableDebugMilestones || this.enableDebugMilestonesDetails || this.enableDebugTrace || this.enableDebugErrors || this.enableDebugTraceFailures) && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugMilestonesDetails() {
        return ( (this.enableDebugMilestonesDetails || this.enableDebugTrace) && this.script != null)
    }

    @NonCPS
    public boolean shouldDebugDiscoveryProgressHighlights() {
        return (this.enableDebugDiscoveryProgressHighlights && this.script != null)
    }

    private boolean hasMatchingNodeForLabelExpression(String labelExpression) {
        if (this.useDirectNodeLabelLookup) {
            return hasMatchingNodeForLabelExpressionDirectly(labelExpression)
        }

        List nodes = this.script.nodesByLabel(label: labelExpression, offline: true)
        return nodes != null && !nodes.isEmpty()
    }

    @NonCPS
    private static boolean hasMatchingNodeForLabelExpressionDirectly(String labelExpression) {
        Label label = Label.get(labelExpression)
        return label != null && !label.getNodes().isEmpty()
    }

    /**
     * Extreme debugging, from groovy to system printouts (e.g. to
     * Jenkins server logs); this.script is not required in this case.
     */
    @NonCPS
    public boolean shouldDebugSysprint() {
        return ( this.enableDebugSysprint )
    }

    /**
     * Return {@code true} if "dynacfgOrig" argument contains fields used in
     * {@link #prepareDynamatrix} that need recalculation or otherwise
     * would be ignored by {@link #generateBuild}.
     *
     * @see #clearNeedsPrepareDynamatrixClone
     * @see #clearMapNeedsPrepareDynamatrixClone
     * @see #prepareDynamatrix
     */
    def needsPrepareDynamatrixClone(Map dynacfgOrig = [:]) {
        if (Utils.isListNotEmpty(dynacfgOrig?.requiredNodelabels)) {
            if (Utils.isListNotEmpty(dynacfg.requiredNodelabels)) {
                if (dynacfg.requiredNodelabels != dynacfgOrig.requiredNodelabels) {
                    // Different set than before
                    return true
                }
            } else {
                // There was no constraint before
                return true
            }
        } // there is no else: if original dynamatrix had the constraint, we do not clear it

        if (Utils.isListNotEmpty(dynacfgOrig?.excludedNodelabels)) {
            if (Utils.isListNotEmpty(dynacfg.excludedNodelabels)) {
                if (dynacfg.excludedNodelabels != dynacfgOrig.excludedNodelabels) {
                    // Different set than before
                    return true
                }
            } else {
                // There was no constraint before
                return true
            }
        } // there is no else: if original dynamatrix had the constraint, we do not clear it

        if (Utils.isListNotEmpty(dynacfgOrig?.dynamatrixAxesLabels)) {
            if (Utils.isListNotEmpty(dynacfg.dynamatrixAxesLabels)) {
                if (dynacfg.dynamatrixAxesLabels != dynacfgOrig.dynamatrixAxesLabels) {
                    // Different set than before
                    return true
                }
            } else {
                // There was no constraint before? Should not get here...
                return true
            }
        } // there is no else: if original dynamatrix had the constraint, we do not clear it

        if (Utils.isStringNotEmpty(dynacfgOrig?.commonLabelExpr)) {
            if (Utils.isStringNotEmpty(dynacfg.commonLabelExpr)) {
                if (dynacfg.commonLabelExpr != dynacfgOrig.commonLabelExpr) {
                    // Different set than before
                    return true
                }
            } else {
                // There was no constraint before? Should not get here...
                return true
            }
        } // there is no else: if original dynamatrix had the constraint, we do not clear it

        // No critical fields redefined
        return false
    }

    /**
     * Return a clone of "dynacfgOrig" map, from which certain keys are
     * removed so they can be subsequently re-initialized by the caller.
     *
     * @see #clearNeedsPrepareDynamatrixClone
     * @see #needsPrepareDynamatrixClone
     * @see #prepareDynamatrix
     */
    static def clearMapNeedsPrepareDynamatrixClone(Map dynacfgOrig = [:]) {
        Map dc = (Map)(dynacfgOrig?.clone())
        if (dc?.commonLabelExpr)
            dc.remove('commonLabelExpr')
        if (dc?.dynamatrixAxesLabels)
            dc.remove('dynamatrixAxesLabels')
        if (dc?.excludedNodelabels)
            dc.remove('excludedNodelabels')
        if (dc?.requiredNodelabels)
            dc.remove('requiredNodelabels')
        return dc
    }

    /**
     * We are reusing a {@link Dynamatrix} object, maybe a clone.
     * Wipe {@link #dynacfg} data points that may impact re-init later
     * with {@link #prepareDynamatrix}.
     *
     * @see #needsPrepareDynamatrixClone
     * @see #clearMapNeedsPrepareDynamatrixClone
     * @see #prepareDynamatrix
     */
    def clearNeedsPrepareDynamatrixClone(Map dynacfgOrig = [:]) {
        boolean debugTrace = this.shouldDebugTrace()
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): Clearing certain pre-existing data points from dynacfg object"
        this.dynacfg.clearNeedsPrepareDynamatrixClone(dynacfgOrig)
        this.buildLabelsAgents = [:]
        this.effectiveAxes = []
        this.buildLabelCombos = []
        this.buildLabelCombosFlat = []

        // GC this to be sure:
        //this.nodeCaps = null
        nodeCaps = null

        return this
    }

    /**
     * Initialize properties of the current {@link Dynamatrix} object,
     * using entries of the {@code dynacfgOrig} map with certain keys.
     *
     * @see #clearNeedsPrepareDynamatrixClone
     * @see #clearMapNeedsPrepareDynamatrixClone
     * @see #needsPrepareDynamatrixClone
     */
    def prepareDynamatrix(Map dynacfgOrig = [:]) {
        boolean debugErrors = this.shouldDebugErrors()
        boolean debugTrace = this.shouldDebugTrace()
        boolean debugTraceResolver = this.shouldDebugTraceResolver()
        boolean debugMilestones = this.shouldDebugMilestones()
        boolean debugMilestonesDetails = this.shouldDebugMilestonesDetails()

        // Avoid NPEs (TBD: and changing the original Map's entries unexpectedly
        // commented away currently - this may misbehave vs. generateBuild() =>
        // use of script delegate => caller's original dynacfgPipeline when
        // resolving stage closures):
        if (dynacfgOrig == null) {
            dynacfgOrig = [:]
//        } else {
//            dynacfgOrig = (Map)(dynacfgOrig.clone())
        }

        if (dynacfgOrig.containsKey('dynamatrixGithubNotificationContext')) {
            this.dynamatrixGithubNotificationContext = dynacfgOrig.dynamatrixGithubNotificationContext
        }

        this.reportedTooManyRestarts = false
        if (dynacfgOrig.containsKey('thresholdTooManyRestarts')) {
            try {
                Integer i = "${dynacfgOrig.thresholdTooManyRestarts}".toInteger()
                if (i > 0) {
                    this.thresholdTooManyRestarts = i
                }
            } catch (Throwable ignored) {}
        }

        //if (debugErrors) this.script.println "[WARNING] NOT FULLY IMPLEMENTED: Dynamatrix.prepareDynamatrix()"

        // Note: in addition to standard contents of class DynamatrixConfig,
        // the Map passed by caller may contain "defaultDynamatrixConfig" as
        // a key for a String value to specify default pre-sets, e.g. "C".
        // It can also contain a special Map to manage merge-mode of custom
        // provided value to "replace" same-named defaults or "merge" with
        // them -- dynacfgOrig.mergeMode["dynacfgFieldNameString"]="merge"

        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): Initial dynacfg: ${Utils.castString(dynacfg)}\nParameter dynacfgOrig: ${Utils.castString(dynacfgOrig)}"
        def sanityRes = dynacfg.initDefault(dynacfgOrig)
        if (sanityRes != true) {
            if (sanityRes instanceof String) {
                if (debugErrors) this.script.println sanityRes
            }
            // Assumed non-fatal - fields seen that are not in standard config
        }
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): After cfg merge: dynacfg: ${Utils.castString(dynacfg)}\nwith result ${Utils.castString(sanityRes)}"

        sanityRes = dynacfg.sanitycheckDynamatrixAxesLabels()
        if (sanityRes != true) {
            if (sanityRes instanceof String) {
                if (debugErrors) this.script.println "[ERROR] prepareDynamatrix(): ${sanityRes}"
            } else {
                if (debugErrors) this.script.println "[ERROR] prepareDynamatrix(): No 'dynamatrixAxesLabels' were provided, nothing to generate"
            }
            return null
        }
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): Initially requested dynamatrixAxesLabels: " + dynacfg.dynamatrixAxesLabels

        // TODO: Cache as label-mapped hash in dynamatrixGlobals so re-runs for
        // other configs for same builder would not query and parse real Jenkins
        // worker labels again and again.
        // commonLabelExpr is used only for node filtering at discovery time.
        // The constraint is applied to build label expressions at the
        // generateBuildConfigSet level via getConstraintsNodelabels(), which
        // now includes commonLabelExpr alongside requiredNodelabels and
        // excludedNodelabels. This ensures proper node-matching validation
        // before stage generation, avoiding the post-hoc filtering problem
        // where appended constraints created expressions that matched no nodes.
        def nodeFilterExpr = dynacfg.commonLabelExpr
        if (nodeFilterExpr == null) nodeFilterExpr = ""

        // Inheritance in groovy for class fields is weird, so below
        // we use this temporary object as defined in caller's scope
        NodeCaps tmpNodeCaps = (this.nodeCaps != null && this.nodeCaps.isInitialized) ? this.nodeCaps : new NodeCaps(
            this.script,
            nodeFilterExpr,
            debugTrace,
            debugErrors,
            debugTraceResolver)

        //this.nodeCaps = null // kick GC
        nodeCaps = tmpNodeCaps
        this.nodeCaps = tmpNodeCaps
        if (debugTrace) {
            this.script.println "[DEBUG] prepareDynamatrix(): collected nodeCaps: " + Utils.castString(nodeCaps)
            this.script.println "[DEBUG] prepareDynamatrix(): collected nodeCaps.nodeData: " + Utils.castString(nodeCaps.nodeData)
            nodeCaps.printDebug()
            this.script.println "[DEBUG] prepareDynamatrix(): collected this.nodeCaps: " + Utils.castString(this.nodeCaps)
            this.script.println "[DEBUG] prepareDynamatrix(): collected this.nodeCaps.nodeData: " + Utils.castString(this.nodeCaps.nodeData)
            this.nodeCaps.printDebug()
            this.script.println "[DEBUG] prepareDynamatrix(): collected tmpNodeCaps: " + Utils.castString(tmpNodeCaps)
            this.script.println "[DEBUG] prepareDynamatrix(): collected tmpNodeCaps.nodeData: " + Utils.castString(tmpNodeCaps.nodeData)
            tmpNodeCaps.printDebug()
        }

        // Original request could have regexes or groovy-style substitutions
        // to expand. The effectiveAxes is generally a definitive set of
        // sets of exact axis names, e.g. ['ARCH', 'CLANGVER', 'OS'] and
        // ['ARCH', 'GCCVER', 'OS'] as expanded from '${COMPILER}VER' part:
        this.effectiveAxes = []
        dynacfg.dynamatrixAxesLabels.each() {def axis ->
            //TreeSet effAxis = this.nodeCaps.resolveAxisName(axis).sort()
            //TreeSet effAxis = nodeCaps.resolveAxisName(axis).sort()
            TreeSet effAxis = Utils.sortSafeForCPS(tmpNodeCaps.resolveAxisName(axis))
            if (debugTraceResolver) this.script.println "[DEBUG] prepareDynamatrix(): converted axis argument '${axis}' into: " + effAxis
            this.effectiveAxes << effAxis
        }
        this.effectiveAxes = Utils.sortSafeForCPS(this.effectiveAxes)
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): Initially detected effectiveAxes: " + this.effectiveAxes

        // By this point, a request for ['OS', '${COMPILER}VER', ~/ARC.+/]
        // yields [[OS], [ARCH], [CLANGVER, GCCVER]] from which we want to
        // get a set with two sets of axes that can do our separate builds:
        // [ [OS, ARCH, CLANGVER], [OS, ARCH, GCCVER] ]
        // ...and preferably really sorted :)
        this.effectiveAxes = Utils.sortSafeForCPS(Utils.cartesianSquared(this.effectiveAxes))
        if (this.effectiveAxes.size() > 0) {
            // We want set of sets for processing below
            def listCount = 0
            for (def i = 0; i < this.effectiveAxes.size(); i++) {
                if (Utils.isList(this.effectiveAxes[i])) { listCount++ }
            }

            if (listCount == 0) {
                // If we only got one list/set like [OS, ARCH] - then
                // remake it into a set that contains one set
                this.effectiveAxes = [this.effectiveAxes]
            } else if (listCount != this.effectiveAxes.size()) {
                // Turn any non-list/set items into sets of one entry
                Set arr = []
                for (def i = 0; i < this.effectiveAxes.size(); i++) {
                    if (Utils.isList(this.effectiveAxes[i])) {
                        arr << this.effectiveAxes[i]
                    } else {
                        arr << [this.effectiveAxes[i]]
                    }
                }
                this.effectiveAxes = arr
            }
        }
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): Final detected effectiveAxes: " + this.effectiveAxes

        //this.nodeCaps.enableDebugTrace = true
        //nodeCaps.enableDebugTrace = true
        //tmpNodeCaps.enableDebugTrace = true
        // Prepare all possible combos of requested axes (meaning we can
        // request a build agent label "A && B && C" and all of those
        // would work with our currently defined agents). The buildLabels
        // are expected to provide good uniqueness thanks to the SortedSet
        // of effectiveAxes and their values that we would look into.
        this.buildLabelCombos = []
        if (debugTrace) {
            //this.script.println "[DEBUG] prepareDynamatrix(): looking for axis values in this.nodeCaps.nodeData.keySet(): " + Utils.castString(this.nodeCaps.nodeData.keySet())
            //this.script.println "[DEBUG] prepareDynamatrix(): looking for axis values in nodeCaps.nodeData.keySet(): " + Utils.castString(nodeCaps.nodeData.keySet())
            this.script.println "[DEBUG] prepareDynamatrix(): looking for axis values in tmpNodeCaps.nodeData.keySet(): " + Utils.castString(tmpNodeCaps.nodeData.keySet())
        }
        //this.nodeCaps.
        //nodeCaps.
        tmpNodeCaps.nodeData.keySet().each() {String nodeName ->
            // Looking at each node separately allows us to be sure that any
            // combo of axis-values (all of which it allegedly provides)
            // can be fulfilled
            ArrayList nodeAxisCombos = []
            this.effectiveAxes.each() {def axisSet ->
                // Now looking at one definitive set of axis names that
                // we would pick supported values for, by current node:
                ArrayList axisCombos = []
                axisSet.each() {def axis ->
                    if (debugTraceResolver) this.script.println "[DEBUG] prepareDynamatrix(): querying values for axis '${Utils.castString(axis)}' collected for node '${Utils.castString(nodeName)}'..."
                    //def tmpset = this.nodeCaps.resolveAxisValues(axis, nodeName, true)
                    //def tmpset = nodeCaps.resolveAxisValues(axis, nodeName, true)
                    def tmpset = tmpNodeCaps.resolveAxisValues(axis, nodeName, true)
                    if (debugTraceResolver) this.script.println "[DEBUG] prepareDynamatrix(): querying values for axis '${Utils.castString(axis)}' collected for node '${Utils.castString(nodeName)}': got tmpset: ${Utils.castString(tmpset)}"
                    // Got at least one usable key=value string?
                    if (tmpset != null && tmpset.size() > 0) {
                        // TODO: Value constraints and classification
                        // (mayFail etc) probably belong here
                        axisCombos << Utils.sortSafeForCPS(tmpset)
                    }
                }

                if (axisCombos.size() > 0) {
                    // Collect realistic values of each axis for this node
                    if (axisCombos.size() == axisSet.size()) {
                        // Only collect combos which cover all requested axes
                        // e.g. if some build host does not declare the ARCH(es)
                        // it can build for, and we require to know it - ignore
                        // that node
                        // TODO: Something around constraints and classification
                        // (is axis required? etc) might belong here
                        axisCombos = Utils.sortSafeForCPS(axisCombos)
                        nodeAxisCombos << axisCombos
                    } else {
                        if (debugTraceResolver) this.script.println "[DEBUG] prepareDynamatrix(): ignored buildLabelCombos collected for node ${nodeName} with requested axis set ${axisSet}: only got " + axisCombos
                    }
                }
            }
            if (nodeAxisCombos.size() > 0) {
                // It is okay if several nodes can run a build
                // which matches the given requirements
                nodeAxisCombos = Utils.sortSafeForCPS(nodeAxisCombos)
                this.buildLabelCombos << nodeAxisCombos
            }
        }
        this.buildLabelCombos = Utils.sortSafeForCPS(this.buildLabelCombos)
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): Initially detected buildLabelCombos (still grouped per node): " + this.buildLabelCombos
        // a request for dynamatrixAxesLabels: ['OS', '${COMPILER}VER', ~/ARC.+/]
        // on testbed got us this:
        // [         //### buildLabelCombos itself
        //  [        //###  one node that served all needed labels for both GCCVER and CLANGVER (one of nodeResults)
        //   [[ARCH=amd64, ARCH=i386], [OS=openindiana], [GCCVER=10, GCCVER=4.4.4, GCCVER=4.9, GCCVER=6, GCCVER=7]],
        //   [[ARCH=amd64, ARCH=i386], [OS=openindiana], [CLANGVER=8, CLANGVER=9]]    //### one of nodeAxisCombos, here with 3 sets of axisValues inside
        //  ], [     //###  second node that served all needed labels for at least one combo
        //   [[OS=linux], [ARCH=armv7l, ARCH=i386, ARCH=x86_64], [GCCVER=4.8, GCCVER=4.9, GCCVER=5, GCCVER=7]]
        //  ]        //###  ignored one node that did not declare any ARCH
        // ]

        this.buildLabelCombosFlat = new HashSet()
        this.buildLabelCombos.each() {def nodeResults ->
            nodeResults.each() {def nodeAxisCombos ->
                // this nodeResults contains the set of sets of label values
                // supported for one of the original effectiveAxes requirements,
                // where each of nodeAxisCombos contains a set of axisValues
                if (debugTraceResolver) this.script.println "[DEBUG] prepareDynamatrix(): Expanding : " + nodeAxisCombos
                List tmp = Utils.sortSafeForCPS(Utils.cartesianSquared(nodeAxisCombos as Iterable))
                // Revive combos that had only one hit and were flattened
                // into single items (strings) instead of Sets (of Sets)
                if (tmp.size() > 0) {
                    for (Integer i = 0; i < tmp.size(); i++) {
                        if (!Utils.isList(tmp[i])) { tmp[i] = [tmp[i]] }
                    }
                }
                if (debugTraceResolver) this.script.println "[DEBUG] prepareDynamatrix(): Expanded into : " + tmp
                // Add members of tmp (many sets of unique key=value combos
                // for each axis) as direct members of buildLabelCombosFlat
                this.buildLabelCombosFlat += tmp
            }
        }

        // Convert Sets of Sets of strings in buildLabelCombos into the
        // array of strings (keys of the BLA Map) we can feed into the
        // agent requirements of generated pipeline stages:
        this.buildLabelsAgents = Utils.mapBuildLabelExpressions(this.buildLabelCombosFlat)

        // commonLabelExpr is no longer appended here. It is now included in
        // getConstraintsNodelabels() and applied at the generateBuildConfigSet
        // level, where node-matching validation filters out combos that match
        // no nodes. This avoids the problem where appending commonLabelExpr
        // to axis-based expressions created combined expressions that Jenkins
        // label matching could not resolve, even though the underlying nodes
        // were discovered from agents that satisfied the constraint.

        String blaStr = ""
        this.buildLabelsAgents.keySet().each() {String ble ->
            blaStr += "\n    '${ble}' => " + this.buildLabelsAgents[ble]
        }
        if (debugTrace) this.script.println "[DEBUG] prepareDynamatrix(): detected ${this.buildLabelsAgents.size()} buildLabelsAgents combos:" + blaStr

        return true
    }

    /** Returns a set of (unique) {@link DynamatrixSingleBuildConfig} items */
//    @NonCPS
    Set<DynamatrixSingleBuildConfig> generateBuildConfigSet(Map dynacfgOrig = [:]) {
        boolean debugErrors = this.shouldDebugErrors()
        boolean debugTrace = this.shouldDebugTrace()
        boolean debugTraceResolver = this.shouldDebugTraceResolver()
        boolean debugMilestones = this.shouldDebugMilestones()
        boolean debugMilestonesDetails = this.shouldDebugMilestonesDetails()
        boolean discoveryProgress = this.shouldDebugDiscoveryProgressHighlights()
        long discoveryStartedAt = discoveryProgress ? System.nanoTime() : 0L

        // Use a separate copy of the configuration for this build
        // since different scenarios may be customized - although
        // they all take off from the same baseline setup...
        DynamatrixConfig dynacfgBuild = this.dynacfg.clone()
        dynacfgBuild.initDefault(dynacfgOrig)

        if (this.buildLabelsAgents.size() == 0 && dynacfgBuild.dynamatrixRequiredLabelCombos.size() == 0) {
            if (debugErrors) this.script.println "[ERROR] generateBuildConfigSet() : should call prepareDynamatrix() first, or that found nothing usable"
            return null
        }

        // We will generate build stages for each of the agent labels
        // referenced in this Map's keys. Some labels are announced
        // by workers themselves (nodeCaps), others may be required
        // additionally by the callers at their discretion, and then
        // filtered with excludeCombos in the end:
        Map buildLabelsAgentsBuild = [:]
        buildLabelsAgentsBuild += this.buildLabelsAgents
        if (dynacfgBuild.dynamatrixRequiredLabelCombos.size() > 0) {
            // dynamatrixRequiredLabelCombos: convert from a Set of
            // key=value pairs into a Map, to process similar to
            // labels announced by build nodes, including use in
            // `agent { label 'expr' }` clauses
            if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): buildLabelsAgentsBuild before requiredLabelCombos: ${buildLabelsAgentsBuild}"
            buildLabelsAgentsBuild += Utils.mapBuildLabelExpressions(dynacfgBuild.dynamatrixRequiredLabelCombos)
        }
        if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): buildLabelsAgentsBuild: ${buildLabelsAgentsBuild}"

        // Here we will collect axes that come from optional dynacfg fields
        Set<Set> virtualAxes = []

        // Process the map of "virtual axes": dynamatrixAxesVirtualLabelsMap
        if (dynacfgBuild.dynamatrixAxesVirtualLabelsMap.size() > 0) {
            // Map of "axis: [array, of, values]"
            if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): dynamatrixAxesVirtualLabelsMap: ${dynacfgBuild.dynamatrixAxesVirtualLabelsMap}"
            Set dynamatrixAxesVirtualLabelsCombos = []
            dynacfgBuild.dynamatrixAxesVirtualLabelsMap.keySet().each() {def k ->
                // Keys of the map, e.g. 'CSTDVARIANT' for strings ('c', 'gnu')
                // or 'CSTDVERSION_${KEY}' for submaps (['c': '99', 'cxx': '98'])
                def vals = dynacfgBuild.dynamatrixAxesVirtualLabelsMap[k]
                if (!Utils.isList(vals) || vals.size() == 0) {
                    if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): dynamatrixAxesVirtualLabelsMap: SKIPPED key '${k}': its value is not a list: ${Utils.castString(vals)}"
                    return // continue
                }

                // Collect possible values of this one key
                Set keyvalues = []
                vals.each() {def v ->
                    // Store each value of the provided axis as a set with
                    // one item (if a string) or more (if an expanded map)
                    Set vv = []
                    if (Utils.isMap(v) && k.contains('${KEY}')) {
                        v.keySet().each() {def subk ->
                            def dk = k.replaceFirst(/\$\{KEY\}/, subk)
                            vv << "${dk}=${v[subk]}"
                        }
                    }

                    if (vv.size() == 0) {
                        def dk = k.replaceFirst(/\$\{KEY\}/, 'DEFAULT')
                        vv = ["${dk}=${v}"]
                    }

                    keyvalues << vv
                }

                if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): combining dynamatrixAxesVirtualLabelsCombos: ${dynamatrixAxesVirtualLabelsCombos}\n    with keyvalues: ${keyvalues}"
                dynamatrixAxesVirtualLabelsCombos = new HashSet(Utils.cartesianProduct(dynamatrixAxesVirtualLabelsCombos, keyvalues) as Collection)
            }

            if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): " +
                "combining dynamatrixAxesVirtualLabelsCombos: ${dynamatrixAxesVirtualLabelsCombos}" +
                "\n    with virtualAxes: ${virtualAxes}" +
                "\ndynacfgBuild.dynamatrixAxesVirtualLabelsMap.size()=${dynacfgBuild.dynamatrixAxesVirtualLabelsMap.size()} " +
                "virtualAxes.size()=${virtualAxes.size()} " +
                "dynamatrixAxesVirtualLabelsCombos.size()=${dynamatrixAxesVirtualLabelsCombos.size()}"

            // TODO: Will we have more virtualAxes inputs, or might just use assignment here?
            virtualAxes = new HashSet<Set>(Utils.cartesianProduct(dynamatrixAxesVirtualLabelsCombos, virtualAxes) as Collection)

            if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): ended up with virtualAxes: ${virtualAxes}"
        }

        // dynamatrixAxesCommonEnv + dynamatrixAxesCommonEnvCartesian
        if (dynacfgBuild.dynamatrixAxesCommonEnvCartesian.size() > 0) {
            dynacfgBuild.dynamatrixAxesCommonEnv += Utils.cartesianSquared(dynacfgBuild.dynamatrixAxesCommonEnvCartesian)
        }

        // dynamatrixAxesCommonOpts + dynamatrixAxesCommonOptsCartesian
        if (dynacfgBuild.dynamatrixAxesCommonOptsCartesian.size() > 0) {
            dynacfgBuild.dynamatrixAxesCommonOpts += Utils.cartesianSquared(dynacfgBuild.dynamatrixAxesCommonOptsCartesian)
        }

        if (discoveryProgress) {
            this.script.println "[DISCOVERY-PROGRESS] setup and axis expansion took " +
                ((System.nanoTime() - discoveryStartedAt) / 1000000L) + " ms; dimensions: " +
                "build labels=${buildLabelsAgentsBuild.size()}, virtual axes=${virtualAxes.size()}, " +
                "common env=${dynacfgBuild.dynamatrixAxesCommonEnv.size()}, " +
                "common opts=${dynacfgBuild.dynamatrixAxesCommonOpts.size()}"
        }

        // Uncomment this to enforce debugging from this point on:
        //this.enableDebugTrace = true
        //dynamatrixGlobalState.enableDebugTrace = true
        //debugTrace = this.shouldDebugTrace()
        //debugErrors = this.shouldDebugErrors()
        //debugMilestones = this.shouldDebugMilestones()
        //debugMilestonesDetails = this.shouldDebugMilestonesDetails()

        if (true) { // scope
            def countCombos = 1
            if (buildLabelsAgentsBuild.size() > 0) {
                countCombos *= buildLabelsAgentsBuild.size()
            }
            if (virtualAxes.size() > 0) {
                countCombos *= virtualAxes.size()
            }
            if (dynacfgBuild.dynamatrixAxesCommonEnv.size() > 0) {
                countCombos *= dynacfgBuild.dynamatrixAxesCommonEnv.size()
            }
            if (dynacfgBuild.dynamatrixAxesCommonOpts.size() > 0) {
                countCombos *= dynacfgBuild.dynamatrixAxesCommonOpts.size()
            }
            if (countCombos > 1) {
                if (debugMilestonesDetails) {
                    this.script.println "[DEBUG] generateBuildConfigSet(): " +
                        "expecting at most ${countCombos} combinations with: " +
                        buildLabelsAgentsBuild.size() + " buildLabelsAgentsBuild, " +
                        virtualAxes.size() + " virtualAxes, " +
                        dynacfgBuild.dynamatrixAxesCommonEnv.size() + " dynamatrixAxesCommonEnv, " +
                        dynacfgBuild.dynamatrixAxesCommonOpts.size() + " dynamatrixAxesCommonOpts"
                } else {
                    this.script.println "generateBuildConfigSet: " +
                        "expecting to process ${countCombos} combinations " +
                        "of requested matrix axis values, against " +
                        "${dynacfgBuild.excludeCombos.size()} excludeCombos and " +
                        "${dynacfgBuild.requiredNodelabels.size()} requiredNodelabels and " +
                        "${dynacfgBuild.excludedNodelabels.size()} excludedNodelabels and " +
                        "${dynacfgBuild.allowedFailure.size()} allowedFailure cases. " +
                        "This can take some time."
                }
            }
        }

        // FIXME: Clean up unresolvable combos that appeared from expansion
        // like "${COMPILER}VER" axis and "CLANGVER=11" announced by an agent
        // but that agent does not announce a "COMPILER=CLANG". Such build
        // candidates should be ignored; currently they hang waiting for a
        // worker to implement them. Note this concept differs from some
        // requiredCombos we might use to have Jenkins boot some workers.

        // Quick safe pre-filter, in case that user-provided constraints
        // only impact one type of axis:
        long quickPrefilterStartedAt = discoveryProgress ? System.nanoTime() : 0L
        int quickPrefilterRemoved = 0
        if (dynacfgBuild.excludeCombos.size() > 0) {
            if (debugMilestonesDetails) this.script.println "[DEBUG] generateBuildConfigSet(): quick cleanup: excludeCombos: ${dynacfgBuild.excludeCombos}"

            def removed = 0
            if (buildLabelsAgentsBuild.size() > 0) {
                DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(this.script)
                def tmp = buildLabelsAgentsBuild.clone()
                tmp.keySet().each() {String ble ->
                    dsbc.buildLabelExpression = ble
                    dsbc.buildLabelSet = buildLabelsAgentsBuild[ble]
                    if (dsbc.matchesConstraints(dynacfgBuild.excludeCombos)) {
                        buildLabelsAgentsBuild.remove(ble)
                        if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): quick cleanup removed: ble: ${ble}"
                        removed++
                    }
                }
                if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): remains after quick cleanup: buildLabelsAgentsBuild(ble's): ${buildLabelsAgentsBuild.size()}"
            }

            if (virtualAxes.size() > 0) {
                DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(this.script)
                def tmp = virtualAxes.clone()
                tmp.each() {def virtualLabelSet ->
                    dsbc.virtualLabelSet = (virtualLabelSet as Set)
                    if (dsbc.matchesConstraints(dynacfgBuild.excludeCombos)) {
                        virtualAxes.remove(virtualLabelSet)
                        if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): quick cleanup removed: virtualLabelSet: ${virtualLabelSet}"
                        removed++
                    }
                }
                if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): remains after quick cleanup: virtualAxes(virtualLabelSet's): ${virtualAxes.size()}"
            }

            if (dynacfgBuild.dynamatrixAxesCommonEnv.size() > 0) {
                DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(this.script)
                def tmp = dynacfgBuild.dynamatrixAxesCommonEnv.clone()
                tmp.each() {def envvarSet ->
                    dsbc.envvarSet = (envvarSet as Set)
                    if (dsbc.matchesConstraints(dynacfgBuild.excludeCombos)) {
                        dynacfgBuild.dynamatrixAxesCommonEnv.remove(envvarSet)
                        if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): quick cleanup removed: envvarSet: ${envvarSet}"
                        removed++
                    }
                }
                if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): remains after quick cleanup: dynamatrixAxesCommonEnv(envvarSet's): ${dynacfgBuild.dynamatrixAxesCommonEnv.size()}"
            }

            if (dynacfgBuild.dynamatrixAxesCommonOpts.size() > 0) {
                DynamatrixSingleBuildConfig dsbc = new DynamatrixSingleBuildConfig(this.script)
                def tmp = dynacfgBuild.dynamatrixAxesCommonOpts.clone()
                tmp.each() {def clioptSet ->
                    dsbc.clioptSet = (clioptSet as Set)
                    if (dsbc.matchesConstraints(dynacfgBuild.excludeCombos)) {
                        dynacfgBuild.dynamatrixAxesCommonOpts.remove(clioptSet)
                        if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): quick cleanup removed: clioptSet: ${clioptSet}"
                        removed++
                    }
                }
                if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): remains after quick cleanup: dynamatrixAxesCommonOpts(clioptSet's): ${dynacfgBuild.dynamatrixAxesCommonOpts.size()}"
            }

            if (removed > 0) {
                if (debugMilestones)
                    this.script.println "[DEBUG] generateBuildConfigSet(): quick pass over excludeCombos[] removed ${removed} direct hits from original axis values"

                def countCombos = 1
                if (buildLabelsAgentsBuild.size() > 0) {
                    countCombos *= buildLabelsAgentsBuild.size()
                }
                if (virtualAxes.size() > 0) {
                    countCombos *= virtualAxes.size()
                }
                if (dynacfgBuild.dynamatrixAxesCommonEnv.size() > 0) {
                    countCombos *= dynacfgBuild.dynamatrixAxesCommonEnv.size()
                }
                if (dynacfgBuild.dynamatrixAxesCommonOpts.size() > 0) {
                    countCombos *= dynacfgBuild.dynamatrixAxesCommonOpts.size()
                }
                if (countCombos > 1)
                    if (debugMilestones)
                        this.script.println "[DEBUG] generateBuildConfigSet(): " +
                            "expecting at most ${countCombos} combinations with: " +
                            buildLabelsAgentsBuild.size() + " buildLabelsAgentsBuild, " +
                            virtualAxes.size() + " virtualAxes, " +
                            dynacfgBuild.dynamatrixAxesCommonEnv.size() + " dynamatrixAxesCommonEnv, " +
                            dynacfgBuild.dynamatrixAxesCommonOpts.size() + " dynamatrixAxesCommonOpts"

            }

            quickPrefilterRemoved = removed

        }

        if (discoveryProgress) {
            this.script.println "[DISCOVERY-PROGRESS] quick exclusion prefilter took " +
                ((System.nanoTime() - quickPrefilterStartedAt) / 1000000L) + " ms; removed " +
                "${quickPrefilterRemoved} direct axis values; remaining dimensions: " +
                "build labels=${buildLabelsAgentsBuild.size()}, virtual axes=${virtualAxes.size()}, " +
                "common env=${dynacfgBuild.dynamatrixAxesCommonEnv.size()}, " +
                "common opts=${dynacfgBuild.dynamatrixAxesCommonOpts.size()}"
        }

        // Uncomment here to trace just the exclusions
        //this.enableDebugTrace = true
        //debugTrace = this.shouldDebugTrace()
        //debugErrors = this.shouldDebugErrors()
        //debugMilestones = this.shouldDebugMilestones()
        //debugMilestonesDetails = this.shouldDebugMilestonesDetails()

        // Finally, combine all we have (and remove what we do not want to have)
        Integer removedTotal = 0
        Integer allowedToFailTotal = 0
        long candidateConstructionElapsedNanos = 0L
        long constraintFilteringElapsedNanos = 0L
        int candidateCountBeforeFiltering = 0
        int candidateCountAfterFiltering = 0
        Set<DynamatrixSingleBuildConfig> dsbcSet = []
        buildLabelsAgentsBuild.keySet().each() {String ble ->
            long candidateConstructionStartedAt = discoveryProgress ? System.nanoTime() : 0L
            // We can generate numerous build configs below that
            // would all require this (or identical) agent by its
            // build label expression, so prepare the shared part:
            DynamatrixSingleBuildConfig dsbcBle = new DynamatrixSingleBuildConfig(this.script)
            Set<DynamatrixSingleBuildConfig> dsbcBleSet = []
            Integer removedBle = 0
            Integer allowedToFailBle = 0

            // One of (several possible) combinations of node labels:
            dsbcBle.buildLabelExpression = ble
            dsbcBle.buildLabelSet = buildLabelsAgentsBuild[ble]
            if (dynacfgBuild.stageNameFunc != null) {
                dsbcBle.stageNameFunc = dynacfgBuild.stageNameFunc
            } else {
                if (dynamatrixGlobalState.stageNameFunc != null)
                    dsbcBle.stageNameFunc = dynamatrixGlobalState.stageNameFunc
            }

            // Roll the snowball, let it grow!
            if (dynacfgBuild.dynamatrixAxesCommonOpts.size() > 0) {
                Set<DynamatrixSingleBuildConfig> dsbcBleSetTmp = []
                dynacfgBuild.dynamatrixAxesCommonOpts.each() {Set clioptSet ->
                    DynamatrixSingleBuildConfig dsbcBleTmp = dsbcBle.clone()
                    dsbcBleTmp.clioptSet = clioptSet
                    dsbcBleSetTmp += dsbcBleTmp
                }
                dsbcBleSet = dsbcBleSetTmp
            } else {
                dsbcBleSet = [dsbcBle]
            }

            if (dynacfgBuild.dynamatrixAxesCommonEnv.size() > 0) {
                Set<DynamatrixSingleBuildConfig> dsbcBleSetTmp = []
                dynacfgBuild.dynamatrixAxesCommonEnv.each() {def envvarSet ->
                    dsbcBleSet.each() {DynamatrixSingleBuildConfig tmp ->
                        DynamatrixSingleBuildConfig dsbcBleTmp = tmp.clone()
                        dsbcBleTmp.envvarSet = (envvarSet as Set)
                        dsbcBleSetTmp += dsbcBleTmp
                    }
                }
                dsbcBleSet = dsbcBleSetTmp
            }

            if (virtualAxes.size() > 0) {
                Set<DynamatrixSingleBuildConfig> dsbcBleSetTmp = []
                if (debugTrace) this.script.println "[DEBUG] generateBuildConfigSet(): COMBINING: virtualAxes: ${Utils.castString(virtualAxes)}\nvs. dsbcBleSet: ${dsbcBleSet}"
                virtualAxes.each() {def virtualLabelSet ->
                    //if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): checking virtualLabelSet: ${Utils.castString(virtualLabelSet)}"
                    dsbcBleSet.each() {DynamatrixSingleBuildConfig tmp ->
                        DynamatrixSingleBuildConfig dsbcBleTmp = tmp.clone()
                        //if (debugTraceResolver) this.script.println "[DEBUG] generateBuildConfigSet(): checking virtualLabelSet: ${Utils.castString(virtualLabelSet)} with ${dsbcBleTmp}"
                        dsbcBleTmp.virtualLabelSet = (virtualLabelSet as Set)
                        dsbcBleSetTmp += dsbcBleTmp
                    }
                }
                dsbcBleSet = dsbcBleSetTmp
            }

            // Resolve any extreme compiler/interpreter versions (MAX/MIN/NOT_MAX/!MAX/NOT_MIN/!MIN/EXTREME/EXTREMES/MIN_MAX/!EXTREME/!EXTREMES/!MIN_MAX/NOT_EXTREME/NOT_EXTREMES/NOT_MIN_MAX) and export PYTHON="$it"
            dsbcBleSet.each() { DynamatrixSingleBuildConfig dsbcBleTmp ->
                if (dsbcBleTmp.buildLabelSet != null) {
                    Set newBuildLabelSet = [] as Set
                    String newBle = dsbcBleTmp.buildLabelExpression
                    dsbcBleTmp.buildLabelSet.each() { def label ->
                        String lblStr = label?.toString()
                        if (Utils.isString(label) && (lblStr =~ /^([^=]+)=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX|MAX11|MAX17|MAX23)$/)) {
                            def m = (lblStr =~ /^([^=]+)=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX|MAX11|MAX17|MAX23)$/)
                            String cKey = m[0][1]
                            String mode = m[0][2]
                            Set candidateVersions = this.nodeCaps.resolveAxisValues(cKey, false)
                            Set standardConstraints = []
                            if (dsbcBleTmp.virtualLabelSet != null) {
                                dsbcBleTmp.virtualLabelSet.each() { if (it?.toString()?.startsWith("CSTDVERSION")) standardConstraints << it?.toString() }
                            }
                            String chosenVer = Utils.resolveExtremeVersion(cKey, mode, candidateVersions, standardConstraints, dynacfgBuild.excludeCombos)
                            if (chosenVer != null) {
                                newBuildLabelSet << "${cKey}=${chosenVer}"
                                if (newBle != null) newBle = newBle.replace(lblStr, "${cKey}=${chosenVer}")
                            } else {
                                newBuildLabelSet << lblStr
                            }
                        } else {
                            newBuildLabelSet << (label != null ? lblStr : null)
                        }
                    }
                    dsbcBleTmp.buildLabelSet = newBuildLabelSet
                    dsbcBleTmp.buildLabelExpression = newBle
                }

                // Export chosen PYTHON="$it" into dsbcBleTmp.envvarSet
                Map<String, String> kvMap = dsbcBleTmp.getKVMap(false)
                if (kvMap.containsKey("PYTHONVER") || kvMap.containsKey("PYTHON")) {
                    String pyVer = kvMap.get("PYTHON") ?: kvMap.get("PYTHONVER")
                    if (dsbcBleTmp.envvarSet == null) dsbcBleTmp.envvarSet = [] as Set
                    // Avoid removeIf with closure: CPS transformer cannot handle
                    // Java default methods that take closures (CpsClosure2).
                    // "expected to call java.util.LinkedHashSet.removeIf but wound up
                    // catching org.jenkinsci.plugins.workflow.cps.CpsClosure2.call"
                    Set<String> filteredEnvvarSet = []
                    dsbcBleTmp.envvarSet.each() { def item ->
                        if (!(item?.toString()?.startsWith("PYTHON="))) {
                            filteredEnvvarSet << item
                        }
                    }
                    dsbcBleTmp.envvarSet = filteredEnvvarSet
                    dsbcBleTmp.envvarSet.add("PYTHON=${pyVer}")
                }
            }

            // Resolve any extreme C/C++ standard revisions (MAX/MIN/NOT_MAX/!MAX/NOT_MIN/!MIN/EXTREME/EXTREMES/MIN_MAX/!EXTREME/!EXTREMES/!MIN_MAX/NOT_EXTREME/NOT_EXTREMES/NOT_MIN_MAX) per compiler version
            Set<DynamatrixSingleBuildConfig> dsbcBleSetWithStd = []
            dsbcBleSet.each { DynamatrixSingleBuildConfig dsbcBleTmp ->
                Set extremeVLabels = dsbcBleTmp.virtualLabelSet?.collect { it?.toString() }?.findAll {
                    Utils.isString(it) && (it =~ /^CSTDVERSION(_[A-Za-z0-9]+)?=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX|MAX11|MAX17|MAX23)$/)
                }
                if (!extremeVLabels || extremeVLabels.isEmpty()) {
                    dsbcBleSetWithStd << dsbcBleTmp
                    return
                }

                String compilerLabel = dsbcBleTmp.buildLabelSet?.collect { it?.toString() }?.find { Utils.isString(it) && it =~ /^(GCCVER|CLANGVER|CCVER|CXXVER|COMPILERVER|[A-Za-z0-9_]+VER)=.*/ }
                if (!compilerLabel) {
                    Map<String, String> kv = dsbcBleTmp.getKVMap(false)
                    String cVerKey = kv.keySet().find { it.endsWith("VER") && it != "PYTHONVER" }
                    if (cVerKey) compilerLabel = "${cVerKey}=${kv[cVerKey]}"
                }

                List<Set> resolvedVirtualSets = [dsbcBleTmp.virtualLabelSet ? (new HashSet(dsbcBleTmp.virtualLabelSet.collect { it?.toString() })) : [] as Set]

                // Check if this DSBC has paired extreme labels (e.g. CSTDVERSION_c=MAX and CSTDVERSION_cxx=MAX)
                def vLabelC = extremeVLabels.find { it =~ /^CSTDVERSION_c=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX|MAX11|MAX17|MAX23)$/ }
                def vLabelCxx = extremeVLabels.find { it =~ /^CSTDVERSION_cxx=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX|MAX11|MAX17|MAX23)$/ }

                Set processedExtremeVLabels = [] as Set
                if (vLabelC && vLabelCxx && (dynacfgBuild.dynamatrixAxesVirtualLabelsMap.containsKey('CSTDVERSION_${KEY}') || (vLabelC =~ /^[^=]+=(.+)$/)[0][1] == (vLabelCxx =~ /^[^=]+=(.+)$/)[0][1])) {
                    String mode = (vLabelC =~ /^[^=]+=(.+)$/)[0][1]
                    Collection candidatePairs = dynacfgBuild.dynamatrixAxesVirtualLabelsMap['CSTDVERSION_${KEY}'] ?: []
                    List<Map<String, String>> resolvedPairs = UtilsCStd.resolveExtremeCStdPairs(compilerLabel, mode, candidatePairs, dynacfgBuild.excludeCombos)
                    if (resolvedPairs) {
                        List<Set> newResolvedVirtualSets = []
                        resolvedVirtualSets.each { Set curVSet ->
                            resolvedPairs.each { Map<String, String> pair ->
                                Set newVSet = new HashSet(curVSet)
                                newVSet.remove(vLabelC)
                                newVSet.remove(vLabelCxx)
                                newVSet.add("CSTDVERSION_c=${pair['c']}")
                                newVSet.add("CSTDVERSION_cxx=${pair['cxx']}")
                                newResolvedVirtualSets << newVSet
                            }
                        }
                        resolvedVirtualSets = newResolvedVirtualSets
                        processedExtremeVLabels << vLabelC
                        processedExtremeVLabels << vLabelCxx
                    }
                }

                extremeVLabels.each { def vLabel ->
                    if (processedExtremeVLabels.contains(vLabel)) return
                    def m = (vLabel =~ /^([^=]+)=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX|MAX11|MAX17|MAX23)$/)
                    String labelKey = m[0][1]
                    String mode = m[0][2]

                    if (labelKey in ['CSTDVERSION_DEFAULT', 'CSTDVERSION']) {
                        if (dynacfgBuild.dynamatrixAxesVirtualLabelsMap.containsKey('CSTDVERSION_${KEY}') || labelKey == 'CSTDVERSION_DEFAULT') {
                            Collection candidatePairs = dynacfgBuild.dynamatrixAxesVirtualLabelsMap['CSTDVERSION_${KEY}'] ?: []
                            if (candidatePairs != null && candidatePairs.size() == 1 && (candidatePairs[0] == mode || Utils.isString(candidatePairs[0]))) {
                                candidatePairs = []
                            }
                            List<Map<String, String>> resolvedPairs = UtilsCStd.resolveExtremeCStdPairs(compilerLabel, mode, candidatePairs, dynacfgBuild.excludeCombos)
                            if (resolvedPairs) {
                                List<Set> newResolvedVirtualSets = []
                                resolvedVirtualSets.each { Set curVSet ->
                                    resolvedPairs.each { Map<String, String> pair ->
                                        Set newVSet = new HashSet(curVSet)
                                        newVSet.remove(vLabel)
                                        newVSet.add("CSTDVERSION_c=${pair['c']}")
                                        newVSet.add("CSTDVERSION_cxx=${pair['cxx']}")
                                        newResolvedVirtualSets << newVSet
                                    }
                                }
                                resolvedVirtualSets = newResolvedVirtualSets
                            }
                        } else {
                            String lang = (dynacfgBuild.compilerType == 'CXX') ? 'cxx' : 'c'
                            Collection candidates = dynacfgBuild.dynamatrixAxesVirtualLabelsMap['CSTDVERSION'] ?: []
                            if (candidates != null && candidates.size() == 1 && candidates[0] == mode) candidates = []
                            List<String> chosenVers = UtilsCStd.resolveExtremeCStdVersions(compilerLabel, mode, candidates, dynacfgBuild.excludeCombos, lang)
                            if (chosenVers) {
                                List<Set> newResolvedVirtualSets = []
                                resolvedVirtualSets.each { Set curVSet ->
                                    chosenVers.each { String chosenVer ->
                                        Set newVSet = new HashSet(curVSet)
                                        newVSet.remove(vLabel)
                                        newVSet.add("${labelKey}=${chosenVer}")
                                        newResolvedVirtualSets << newVSet
                                    }
                                }
                                resolvedVirtualSets = newResolvedVirtualSets
                            }
                        }
                    } else {
                        String lang = labelKey.endsWith('_cxx') ? 'cxx' : (labelKey.endsWith('_c') ? 'c' : ((dynacfgBuild.compilerType == 'CXX') ? 'cxx' : 'c'))
                        Collection candidates = dynacfgBuild.dynamatrixAxesVirtualLabelsMap[labelKey] ?: dynacfgBuild.dynamatrixAxesVirtualLabelsMap['CSTDVERSION'] ?: []
                        if (candidates != null && candidates.size() == 1 && candidates[0] == mode) candidates = []
                        List<String> chosenVers = UtilsCStd.resolveExtremeCStdVersions(compilerLabel, mode, candidates, dynacfgBuild.excludeCombos, lang)
                        if (chosenVers) {
                            List<Set> newResolvedVirtualSets = []
                            resolvedVirtualSets.each { Set curVSet ->
                                chosenVers.each { String chosenVer ->
                                    Set newVSet = new HashSet(curVSet)
                                    newVSet.remove(vLabel)
                                    newVSet.add("${labelKey}=${chosenVer}")
                                    newResolvedVirtualSets << newVSet
                                }
                            }
                            resolvedVirtualSets = newResolvedVirtualSets
                        }
                    }
                }

                resolvedVirtualSets.each { Set resolvedVSet ->
                    DynamatrixSingleBuildConfig newDsbc = dsbcBleTmp.clone()
                    newDsbc.virtualLabelSet = resolvedVSet
                    dsbcBleSetWithStd << newDsbc
                }
            }
            dsbcBleSet = dsbcBleSetWithStd

            if (discoveryProgress) {
                candidateConstructionElapsedNanos += System.nanoTime() - candidateConstructionStartedAt
                candidateCountBeforeFiltering += dsbcBleSet.size()
            }

            if (debugMilestonesDetails) {
                this.script.println "[DEBUG] generateBuildConfigSet(): BEFORE EXCLUSIONS: collected ${dsbcBleSet.size()} combos for individual builds with agent build label expression '${ble}'"
                dsbcBleSet.each() {DynamatrixSingleBuildConfig dsbcBleTmp ->
                        this.script.println "[DEBUG] generateBuildConfigSet(): selected combo candidate: ${dsbcBleTmp}"
                }
            }

            // filter away excludeCombos, and possibly cases of allowedFailure
            // (if runAllowedFailure==false)
            // Note that we DO NOT PREFILTER much, because some user-provided
            // exclusion combinations might only make sense in some corner
            // cases (e.g. don't want this "compiler + Crevision" on that OS,
            // but want it on another)
            long constraintFilteringStartedAt = discoveryProgress ? System.nanoTime() : 0L
            if (dynacfgBuild.excludeCombos.size() > 0) {
                def tmp = dsbcBleSet.clone()
                tmp.each() {DynamatrixSingleBuildConfig dsbcBleTmp ->
                    if (dsbcBleTmp.matchesConstraints(dynacfgBuild.excludeCombos)) {
                        // TODO: track isExcluded or just delete items?
                        dsbcBleTmp.isExcluded = true
                        dsbcBleSet.remove(dsbcBleTmp)
                        removedBle++
                        if (debugMilestonesDetails) this.script.println "[DEBUG] generateBuildConfigSet(): excluded combo: ${dsbcBleTmp}\nwith ${dynacfgBuild.excludeCombos}"
                    }
                }
            }

            if (dynacfgBuild.allowedFailure.size() > 0) {
                def tmp = dsbcBleSet.clone()
                tmp.each() {DynamatrixSingleBuildConfig dsbcBleTmp ->
                    if (dsbcBleTmp.matchesConstraints(dynacfgBuild.allowedFailure)) {
                        allowedToFailBle++
                        if (dynacfgBuild.runAllowedFailure) {
                            dsbcBleTmp.isAllowedFailure = true
                        } else {
                            dsbcBleSet.remove(dsbcBleTmp)
                            removedBle++
                            if (debugMilestonesDetails) this.script.println "[DEBUG] generateBuildConfigSet(): excluded combo: ${dsbcBleTmp}\nwith ${dynacfgBuild.allowedFailure} (because we do not runAllowedFailure this time)"
                        }
                    } else {
                        dsbcBleTmp.isAllowedFailure = false
                    }
                }
            }

            if (discoveryProgress) {
                constraintFilteringElapsedNanos += System.nanoTime() - constraintFilteringStartedAt
                candidateCountAfterFiltering += dsbcBleSet.size()
            }

            dsbcSet += dsbcBleSet
            removedTotal += removedBle
            allowedToFailTotal += allowedToFailBle

            if (debugMilestonesDetails) {
                if (removedBle > 0) {
                    this.script.println "[DEBUG] generateBuildConfigSet(): excludeCombos[] matching removed ${removedBle} direct hits from candidate builds for label ${ble}" +
                        ( (!dynacfgBuild.runAllowedFailure && (allowedToFailBle > 0)) ? " including ${allowedToFailBle} items allowed to fail which we would not run" : "" )
                }
                if (dynacfgBuild.runAllowedFailure && allowedToFailBle > 0) {
                    this.script.println "[DEBUG] generateBuildConfigSet(): excludeCombos[] matching marked ${allowedToFailBle} direct hits from candidate builds for label ${ble} as allowed failures"
                }
                this.script.println "[DEBUG] generateBuildConfigSet(): ${dsbcBleSet.size()} candidates collected for label ${ble} which should succeed"
            }

        }

        if (discoveryProgress) {
            this.script.println "[DISCOVERY-PROGRESS] candidate construction and version resolution took " +
                "${candidateConstructionElapsedNanos / 1000000L} ms across ${buildLabelsAgentsBuild.size()} " +
                "build-label expressions; ${candidateCountBeforeFiltering} candidates before filtering"
            this.script.println "[DISCOVERY-PROGRESS] full-config constraint matching took " +
                "${constraintFilteringElapsedNanos / 1000000L} ms; ${candidateCountAfterFiltering} candidates " +
                "remain after exclusions/allowed-failure handling (${removedTotal} removed, " +
                "${allowedToFailTotal} allowed-failure matches)"
        }

        // Do some post-processing related to requiredNodelabels and
        // excludedNodelabels: if dynacfg.getConstraintsNodelabels()
        // returns a not-empty string, we should loop over all above
        // proposed build combos and see how many nodes match them
        // with the bigger label expression. If there is one or more
        // still matching, append the constraint to that combo; but
        // if there are zero matches with the constraint considered,
        // remove the combo from proposals.
        long nodeLabelFilteringStartedAt = discoveryProgress ? System.nanoTime() : 0L
        long nodeLabelLookupElapsedNanos = 0L
        int nodeLabelLookupCount = 0
        int nodeLabelCacheHitCount = 0
        int nodeLabelRemoved = 0
        def constraintsNodelabels = dynacfgBuild.getConstraintsNodelabels()
        if (Utils.isStringNotEmpty(constraintsNodelabels)) {
            if (debugMilestonesDetails) this.script.println "[DEBUG] generateBuildConfigSet(): post-processing selected combos with additional Node Labels constraints: (per-DSBC-label) ${constraintsNodelabels}"

            // Avoid deleting from the Set instance that we are iterating
            Set<DynamatrixSingleBuildConfig> tmp = []
            // Avoid spamming the log about same label constraints
            // (several single-build configs can share those strings)
            Map<String, Boolean> nodeLabelMatchCache = [:]
            dsbcSet.each() {DynamatrixSingleBuildConfig dsbc ->
                String blec = (dsbc.buildLabelExpression + constraintsNodelabels).trim().replaceFirst(/^null/, '').replaceFirst(/^ *\&\& */, '').trim()
                boolean hasMatchingNode
                if (nodeLabelMatchCache.containsKey(blec)) {
                    hasMatchingNode = nodeLabelMatchCache[blec]
                    if (discoveryProgress) nodeLabelCacheHitCount++
                } else {
                    long nodeLabelLookupStartedAt = discoveryProgress ? System.nanoTime() : 0L
                    hasMatchingNode = this.hasMatchingNodeForLabelExpression(blec)
                    nodeLabelMatchCache[blec] = hasMatchingNode
                    if (discoveryProgress) {
                        nodeLabelLookupCount++
                        nodeLabelLookupElapsedNanos += System.nanoTime() - nodeLabelLookupStartedAt
                    }
                }

                if (hasMatchingNode) {
                    // This combo can work with the constraints
                    // Wrap the existing buildLabelExpression in parentheses to preserve
                    // the grouping of axis-derived labels before appending constraints
                    dsbc.buildLabelExpression = "(" + dsbc.buildLabelExpression + ")" + constraintsNodelabels
                    tmp += dsbc
                } else {
                    // Drop this combo as we can not run it anyway
                    dsbc.isExcluded = true
                    nodeLabelRemoved++
                    if (debugMilestonesDetails) this.script.println "[DEBUG] generateBuildConfigSet(): excluded combo: ${dsbc}\nwith Node Labels constraints: (${dsbc.buildLabelExpression}) ${constraintsNodelabels}"
                }
            }
            dsbcSet = tmp

            if (debugMilestonesDetails) this.script.println "[DEBUG] generateBuildConfigSet(): excluded ${nodeLabelRemoved} build combos due to additional Node Labels constraints"
        }

        if (discoveryProgress) {
            if (Utils.isStringNotEmpty(constraintsNodelabels)) {
                this.script.println "[DISCOVERY-PROGRESS] node-label constraint filtering took " +
                    "${(System.nanoTime() - nodeLabelFilteringStartedAt) / 1000000L} ms; " +
                    "${nodeLabelLookupCount} unique ${this.useDirectNodeLabelLookup ? 'direct label API' : 'nodesByLabel'} lookups took " +
                    "${nodeLabelLookupElapsedNanos / 1000000L} ms; reused cached results " +
                    "${nodeLabelCacheHitCount} times; removed ${nodeLabelRemoved} configs"
            } else {
                this.script.println "[DISCOVERY-PROGRESS] node-label constraint filtering skipped (no constraints)"
            }
        }

        if (Utils.isMapNotEmpty(dynacfgBuild.dsbcStageTimeoutSettings)) {
            dsbcSet.each() {DynamatrixSingleBuildConfig dsbc ->
                dsbc.stageTimeoutSettings = dynacfgBuild.dsbcStageTimeoutSettings
            }
        }

        // Uncomment here to just detail the collected combos:
        //this.enableDebugMilestonesDetails = true
        //debugTrace = this.shouldDebugTrace()
        //debugErrors = this.shouldDebugErrors()
        //debugMilestones = this.shouldDebugMilestones()
        //debugMilestonesDetails = this.shouldDebugMilestonesDetails()

        if (true) { // debugMilestonesDetails) {
            String msg = "generateBuildConfigSet(): collected ${dsbcSet.size()} combos for individual builds"
            if (removedTotal > 0) {
                msg += " with ${removedTotal} hits removed from candidate builds matrix"
            }
            if (allowedToFailTotal > 0) {
                msg += ", including ${allowedToFailTotal} combos allowed to fail - which we would " +
                    (dynacfgBuild.runAllowedFailure ? "" : "not ") + "run"
            }
            this.script.println msg
        }

        if (discoveryProgress) {
            this.script.println "[DISCOVERY-PROGRESS] generateBuildConfigSet complete in " +
                "${(System.nanoTime() - discoveryStartedAt) / 1000000L} ms; returned ${dsbcSet.size()} configs"
        }

        if (debugMilestonesDetails) {
            dsbcSet.each() {DynamatrixSingleBuildConfig dsbc ->
                this.script.println "[DEBUG] generateBuildConfigSet(): selected combo final: ${dsbc}"
            }
        }

        return dsbcSet
    } // generateBuildConfigSet()

    /**
     * Helper for {@link #generateBuild} method to not repeat the
     * same code structure in different handled situations.
     */
    private Closure generatedBuildWrapperLayer2 (String stageName, DynamatrixSingleBuildConfig dsbc, Closure body = null) {
    //private Closure generatedBuildWrapperLayer2 (stageName, dsbc, body = null) {
        boolean debugTrace = this.shouldDebugTrace()

        // For delegation to closure and beyond
        def script = this.script
        if (body != null)
            body.delegate.script = this.script

        // echo's below are not debug-decorated, in these cases they are the payload
//CLS//
        return { ->
            script.withEnv(Utils.sortSafeForCPS(dsbc.getKVSet())) { // by side effect, sorting turns the Set into an array
//SCR//                script.script {

                    if (body == null) {
                        if (dsbc.requiresBuildNode) {
                            script.echo "[GENERATED-PARALLELS-INFO] Running stage: ${stageName} with no body, so just showing the resulting environment" // + "\n    for ${Utils.castString(dsbc)}"
                            if (script.isUnix()) {
                                //script.sh "hostname; set"
                                script.sh "hostname; set | egrep '^(ARCH|BITS|COMPILER|CSTD|PWD=|OS|CLANGVER|GCCVER|STAGE|NODE|MATRIX_TAG)'"
                            } else {
                                script.bat "set"
                            }
                        } else {
                            script.echo "[GENERATED-PARALLELS-INFO] Running stage: ${stageName} with no body, and no node{}. So this is it :)"
                        } // if node
                    } else {
                        if (!dsbc.requiresBuildNode) {
                            script.echo "[GENERATED-PARALLELS-WARNING] " +
                                "Running stage: ${stageName} with a body{}, but no node{}. " +
                                "If that body would call some OS interaction, the stage would fail."
                        }

                        if (debugTrace) script.echo "[GENERATED-PARALLELS-DEBUG] " +
                            "Running caller-provided Closure body=${Utils.castString(body)} " +
                            "for stage ${body.delegate.stageName} with " +
                            "dsbc=${Utils.castString(body.delegate.dsbc)}"

                        // Something is very weird with the (ab)use of one
                        // closure instance defined in pipeline for re-use
                        // with many different delegated values. It just
                        // keeps re-using same body.delegate value (or one
                        // of few, which is even less explicable) most of
                        // the time not matching the parallel build scenario.
                        // If the body closure is cloned, it loses even that
                        // way of delegation setup. Passing same delegation
                        // by parameter works, so a clumsy but usable case is:
                        // generatedBuild(...) { delegate ->
                        //     setDelegate(delegate)
                        //     echo "${stageName} ==> ${dsbc.clioptSet.toString()}"
                        // }
                        //NONCLS?// body(body.delegate)
                        body.call(body.delegate)
/*
                        // Alas, this does not work to simplify the pipeline
                        // side of code:
                        def bodyX = { bbody, delegate ->
                            bbody.setDelegate(delegate)
                            bbody()
                        }
                        bodyX(body, body.delegate)
*/

                    } // if body

//SCR//                } // script
            } // withEnv
//CLS//
        } // return a Closure

    }

    /** Helper for {@link #generateBuild} method to not repeat the
     * same code structure in different handled situations.<br/>
     *
     * The stageName may be hard to (re-)calculate and/or
     * may be tweaked for some build scenario, so we pass
     * the string around.
     */
    private Closure generatedBuildWrapperLayer1 (String stageName, DynamatrixSingleBuildConfig dsbc, Closure body = null) {
    //private Closure generatedBuildWrapperLayer1 (stageName, dsbc, body = null) {
//CLS//
        return { ->
//            script.stage(stageName) {
                if (dsbc.enableDebugTrace) script.echo "Running stage: ${stageName}" + "\n  for ${Utils.castString(dsbc)}" + (body == null ? "\n  with a NULL body" : "")
                if (dsbc.isAllowedFailure) {
                    script.catchError(
                        message: "Failed stage which is allowed to fail: ${stageName}" + "\n  for ${Utils.castString(dsbc)}",
                        buildResult: 'SUCCESS', stageResult: 'FAILURE'
                    ) {
                        script.withEnv(['CI_ALLOWED_FAILURE=true']) {
                            Closure payloadLayer2 = dsbc.thisDynamatrix.
                                generatedBuildWrapperLayer2(stageName, dsbc, body)//CLS//.call()
                            return payloadLayer2()
                            //return payloadLayer2
                        }
                    } // catchError
                } else {
                    Closure payloadLayer2 = dsbc.thisDynamatrix.
                        generatedBuildWrapperLayer2(stageName, dsbc, body)//CLS//.call()
                    return payloadLayer2()
                    //return payloadLayer2
                } // if allowedFailure
//            } // stage
//CLS//
        } // return a Closure

    }

    // Follow notes from https://gist.github.com/jimklimov/28e480a635c8de2d0cdf2250a4277c4f
    // to help avoid overlap between objects of parallel stages,
    // causing VERY MISLEADING stuff like:
    // Building with GCC-10 STD=c89 STD=c++98 on x86_64 64 linux-debian11
    // platform for (ARCH_BITS=64&&ARCH64=amd64&&COMPILER=CLANG&&CLANGVER=10&&OS_DISTRO=freebsd12&&OS_FAMILY=bsd)
    // && (nut-builder) && BITS=64&&CSTDVARIANT=c&&CSTDVERSION_c=99&&CSTDVERSION_cxx=98
    // && LANG=C && LC_ALL=C && TZ=UTC (isAllowedFailure) :: as part of slowBuild filter:
    // Default autotools driven build with default warning levels (gnu99/gnu++11)
    // gcc-10 -DHAVE_CONFIG_H -I. -I../include -I../include -std=c89 -m64 -Wall -Wextra -Wsign-compare -Wno-error -MT str.lo -MD -MP -MF .deps/str.Tpo -c str.c  -fPIC -DPIC -o .libs/str.o
    // ...
    // FAILED 'Build' for (ARCH_BITS=64&&ARCH64=amd64&&COMPILER=CLANG&&CLANGVER=10&&OS_DISTRO=freebsd12&&OS_FAMILY=bsd) && (nut-builder) && BITS=64&&CSTDVARIANT=c&&CSTDVERSION_c=99&&CSTDVERSION_cxx=98  &&  LANG=C && LC_ALL=C && TZ=UTC (isAllowedFailure)
    // ... so which platform was it really? which test case? expected fault or not?

    // NOTE: Seems that to ensure object locality, arguments SHOULD NOT be
    // declared with "def" or a specific type!

    /**
     * Helper which returns a Closure for optional build-log trace and
     * execution of the payload without a dedicated build agent.
     */
    Closure generateParstageWithoutAgent (def script, DynamatrixSingleBuildConfig dsbc, String stageName, String sbName, Closure payload) {
    // def generateParstageWithoutAgent(script, dsbc, stageName, sbName, payload) {
        return { ->
            if (dsbc.enableDebugTrace) script.echo "Not requesting any node for stage '${stageName}'" + sbName
            payload()
        }
    }

    /**
     * Helper which returns a Closure for optional build-log trace and
     * execution of the payload on a dedicated build agent selected by
     * the {@code dsbc.buildLabelExpression}.
     */
    Closure generateParstageWithAgentBLE(def script, DynamatrixSingleBuildConfig dsbc, String stageName, String sbName, Closure payload) {
    // def generateParstageWithAgentBLE(script, dsbc, stageName, sbName, payload) {
        return { ->
            if (dsbc.enableDebugTrace) script.echo "Requesting a node by label expression '${dsbc.buildLabelExpression}' for stage '${stageName}'" + sbName
            script.node (dsbc.buildLabelExpression) {
                if (dsbc.enableDebugTrace) script.echo "Starting on node '${script.env?.NODE_NAME}' requested by label expression '${dsbc.buildLabelExpression}' for stage '${stageName}'" + sbName
                dsbc.wsCleanupAttempted = false
                try {
                    payload()
                } finally {
                    attemptEmergencyWorkspaceCleanup(script, dsbc, stageName, sbName)
                }
            } // node
        }
    }

    /**
     * Helper which returns a Closure for optional build-log trace and
     * execution of the payload on a dedicated build agent selected as
     * "any" currently available one.
     */
    Closure generateParstageWithAgentAnon(def script, DynamatrixSingleBuildConfig dsbc, String stageName, String sbName, Closure payload) {
    // def generateParstageWithAgentAnon(script, dsbc, stageName, sbName, payload) {
        return { ->
            if (dsbc.enableDebugTrace) script.echo "Requesting any node for stage '${stageName}'" + sbName
            script.node {
                if (dsbc.enableDebugTrace) script.echo "Starting on node '${script.env?.NODE_NAME}' requested as 'any' for stage '${stageName}'" + sbName
                dsbc.wsCleanupAttempted = false
                try {
                    payload()
                } finally {
                    attemptEmergencyWorkspaceCleanup(script, dsbc, stageName, sbName)
                }
            } // node
        }
    }

    /**
     * Best-effort emergency workspace cleanup, run from a {@code finally}
     * block wrapped around the {@code payload()} call inside {@code node{}}
     * in generateParstageWithAgentBLE()/generateParstageWithAgentAnon() -
     * so it runs after a successful build, a failed one, AND one aborted by
     * dsbc.stageTimeoutSettings (FlowInterruptedException), which otherwise
     * never reaches the normal cleanup code in buildMatrixCellCI() (that
     * code lives at the tail of a "Results" stage which a mid-build timeout
     * skips entirely).
     *
     * Skips already-cleaned or intentionally-kept workspaces via
     * dsbc.wsCleanupAttempted / dsbc.keepWs. Any failure here (e.g. the
     * agent is already disconnected, or so out of space that even the
     * cleanup itself can't run) is logged and swallowed rather than
     * propagated: node-bound commands like cleanWs()/deleteDir() may
     * simply be unreachable by this point, and that must not mask or
     * replace whatever real build/timeout verdict already got recorded.
     */
    void attemptEmergencyWorkspaceCleanup(def script, DynamatrixSingleBuildConfig dsbc, String stageName, String sbName) {
        if (dsbc == null || dsbc.keepWs || dsbc.wsCleanupAttempted) {
            return
        }
        try {
            if (dsbc.enableDebugTrace) script.echo "[DEBUG] Emergency workspace cleanup for stage '${stageName}'" + sbName + " on node '${script.env?.NODE_NAME}' (normal post-build cleanup was not reached)"
            try {
                script.cleanWs()
            } catch (Throwable ignoredCleanWs) {
                script.deleteDir()
            }
            dsbc.wsCleanupAttempted = true
        } catch (Throwable ignored) {
            // Agent may already be disconnected, or disk so full that even
            // a wipe attempt fails - nothing more we can do here; the next
            // job to reuse this workspace slot gets another shot at it via
            // DynamatrixStash.deleteWS() during its checkout.
            script.echo "[WARNING] Emergency workspace cleanup for stage '${stageName}'" + sbName + " could not complete on node '${script.env?.NODE_NAME}': ${ignored}"
        }
    }

    /**
     * Generate a build with returnSet=false and rememberClones=false.
     * @see #generateBuild(Map, Boolean, Boolean, Closure)
     */
    def generateBuild(Map dynacfgOrig = [:], Closure bodyOrig = null) {
        return generateBuild(dynacfgOrig, this.generateBuildReturnSetDefault, false, bodyOrig)
    }

    /**
     * Generate a build with rememberClones=false.
     * @see #generateBuild(Map, Boolean, Boolean, Closure)
     */
    def generateBuild(Map dynacfgOrig = [:], Boolean returnSet, Closure bodyOrig = null) {
        return generateBuild(dynacfgOrig, returnSet, false, bodyOrig)
    }

    /**
     * Returns a Map of stages (which can be passed right into the
     * {@code parallel} step) generated according to "dynacfgOrig".
     * Or a Set, if called from inside a pipeline stage (CPS code) --
     * see "returnSet" parameter.
     */
//    @NonCPS
    def generateBuild(Map dynacfgOrig = [:], Boolean returnSet, Boolean rememberClones, Closure bodyOrig = null) {
        //boolean debugErrors = this.shouldDebugErrors()
        //boolean debugTrace = this.shouldDebugTrace()
        //boolean debugMilestones = this.shouldDebugMilestones()
        boolean debugMilestonesDetails = this.shouldDebugMilestonesDetails()
        if (returnSet == null)
            returnSet = this.generateBuildReturnSetDefault

        if (needsPrepareDynamatrixClone(dynacfgOrig)) {
            if (debugMilestonesDetails
            //|| debugMilestones
            //|| debugErrors
            //|| debugTrace
            ) {
                this.script.println "[DEBUG] generateBuild(): running a configuration that needs a new dynamatrix in a clone"
            }

            String dynamatrixComment = "Clone of ${this.objectID} made in Dynamatrix.generateBuild() because needsPrepareDynamatrixClone()"
            Dynamatrix dmClone = this.clone(dynamatrixComment +
                    (this.shouldDebugTrace() ? " for ${dynacfgOrig}" : ""),
                    rememberClones)
            if (this.shouldDebugTrace())
                dmClone.dynamatrixComment = dynamatrixComment

            dmClone.clearNeedsPrepareDynamatrixClone(dynacfgOrig)
            dmClone.prepareDynamatrix(dynacfgOrig)
            // Don't forget to clear the config, to not loop on this
            return dmClone.generateBuild(
                clearMapNeedsPrepareDynamatrixClone(dynacfgOrig),
                returnSet, rememberClones, bodyOrig)
        }

        Set<List> parallelStages = generateBuildParallelStages(dynacfgOrig, rememberClones, bodyOrig)

        if (returnSet) {
            return parallelStages
        } else {
            // Scope the Map for sake of CPS conversions where we don't want them
            Map<String, Closure> parallelStages_map = [:]
            parallelStages.each { List tup -> parallelStages_map[(String)(tup[0])] = (Closure)(tup[1]) }
            return parallelStages_map
        }
    } // generateBuild()

    /** Return a Set of entries each with a parstage Name, Closure, and DSBC tuple (as a List).
     * Used in generateBuild() to return right away or produce the parallelStages_map, depending on returnSet argument. */
    Set<List> generateBuildParallelStages(Map dynacfgOrig, Boolean rememberClones, Closure bodyOrig) {
        boolean debugErrors = this.shouldDebugErrors()
        boolean debugTrace = this.shouldDebugTrace()
        boolean debugMilestones = this.shouldDebugMilestones()
        boolean debugMilestonesDetails = this.shouldDebugMilestonesDetails()

        Set<DynamatrixSingleBuildConfig> dsbcSet = generateBuildConfigSet(dynacfgOrig)
        Dynamatrix thisDynamatrix = this
        if (this.getCountStagesExpected() == null)
            this.setCountStagesExpected(0)
        this.script.println "[DEBUG] generateBuildParallelStages(): current thisDynamatrix.failFast setting when generating parallelStages: ${thisDynamatrix.failFast}"

        // Consider allowedFailure (if flag runAllowedFailure==true)
        // when preparing the stages below:
        /** `parallelStages` actually contains tuples for mapping <String, Closure> */
        Set<List> parallelStages = []
        this.setCountStagesExpected(this.getCountStagesExpected() + (dsbcSet?.size() ?: 0))
        dsbcSet.each() {DynamatrixSingleBuildConfig dsbcTmp ->
            // copy a unique object ASAP, otherwise stuff gets mixed up
            DynamatrixSingleBuildConfig dsbc = dsbcTmp.clone()
            dsbc.thisDynamatrix = thisDynamatrix
            String stageName = dsbc.stageName()

            if (dsbc.isExcluded) {
                if (debugMilestonesDetails
                //|| debugMilestones
                //|| debugTrace
                ) {
                    this.script.println "[DEBUG] generateBuildParallelStages(): selected combo stageName: ${stageName} marked isExcluded, skipping"
                }
                return // continue
            }

            Closure body = null
            if (bodyOrig != null) {
                String sn = "${stageName}" // ensure a copy
                Map bodyData = [ dsbc: dsbc /*.clone()*/, stageName: sn ]
                body = bodyOrig.dehydrate().rehydrate(bodyData, this.script, this.script)
                body.resolveStrategy = Closure.DELEGATE_FIRST
                if (Utils.isMapNotEmpty(body.delegate)) {
                    body.delegate = (Map)(body.delegate.clone())
                } else {
                    body.delegate = [:]
                }
                body.delegate['dsbc'] = bodyData.dsbc
                body.delegate['stageName'] = bodyData.stageName
            }

            String matrixTag = null
            if (true) { //scope
                def mtMatcher = stageName =~ ~/^(\S*MATRIX_TAG="[^"]+") .*$/
                if (mtMatcher.find()) {
                    matrixTag = mtMatcher[0][1]?.replaceAll('"', '')?.trim()
                    if ("".equals(matrixTag)) matrixTag = null
                }
            }

            // TODO: Fix into DSBC copy of dynacfg for mixed-config jobs?
            // NOTE: vars/prepareDynamatrix passes a null dynacfgOrig for its
            // work (to avoid further re-customizations here)!
            String stashName = dynacfgOrig?.get("stashnameSrc")
            if (stashName == null) {
                // TODO: Parameterize the magic name (dynacfgPipeline) somehow
                //  but so far try to resolve it from calling context
                try {
                    stashName = dynacfgPipeline?.get("stashnameSrc")
                } catch (Throwable ignored) {}
                if (stashName == null) {
                    try {
                        stashName = this.script?.dynacfgPipeline?.get("stashnameSrc")
                    } catch (Throwable ignored) {}
                }
                if (stashName == null) {
                    try {
                        Closure x = {return dynacfgPipeline.get("stashnameSrc")}
                        x = x.dehydrate().rehydrate([:], this.script, this.script)
                        x.resolveStrategy = Closure.DELEGATE_FIRST
                        stashName = x.call()
                    } catch (Throwable ignored) {}
                }
            }

            if (debugMilestonesDetails
            //|| debugMilestones
            //|| debugTrace
            ) {
                this.script.println "[DEBUG] generateBuildParallelStages(): selected combo stageName: ${stageName}"
            }

            // Named closure to call below
            Closure payload = //NONCLS//{
                generatedBuildWrapperLayer1(stageName, dsbc, body)//CLS//.call()
            //NONCLS//}

            // Pattern for code change on the fly:
            if (matrixTag != null) {
                Closure payloadTmp = payload
                payload = { script.withEnv([matrixTag]) { payloadTmp() } }
            }

            String sbName = ""
            if (script?.env?.CI_SLOW_BUILD_FILTERNAME) {
                Closure payloadTmp = payload
                String weStr = "CI_SLOW_BUILD_FILTERNAME=${script.env.CI_SLOW_BUILD_FILTERNAME}"
                payload = { script.withEnv([weStr]) { payloadTmp() } }
                sbName = " :: as part of slowBuild filter: ${script.env.CI_SLOW_BUILD_FILTERNAME}"
            }

            // Used to be '/images/48x48/warning.png', an arg for createSummary()
            // Maybe sourced from https://github.com/jenkinsci/jenkins/blob/master/war/src/main/webapp/images/48x48 :
            def badgeImageDSBCcaughtException = '/images/48x48/aborted.png'	// '/images/svgs/warning.svg'

            // Support optional "failFastSafe" mechanism to raise the "mustAbort" flag
            if (true) { // scoping
                // Note: such implementation effectively relies on the node{}
                // queue, so some stages are in flight and would be allowed
                // to complete, while others not yet started would abort as
                // soon as a node is available to handle them.
                // TODO: If it is possible to cancel them from the queue and
                // not block on waiting, like parallel step "failFast:true"
                // option does, that would be better (cheaper, faster).
                Closure payloadTmp = payload

                payload = {
                    this.runParstageWithFailFast(payloadTmp, dsbc, stageName, sbName)
                }
            }

            if (Utils.isMapNotEmpty(dsbc.stageTimeoutSettings)) {
                // Further parstageCode optional wrapper which limits how much
                // time a stage may run - primarily to retry if an agent node
                // itself gets stuck/disconnected, but Jenkins won't notice:
                //     dsbc.stageTimeoutSettings = {time: 12, unit: "HOURS"}
                Closure payloadTmp = payload

                payload = {
                    this.runParstageWithStageTimeout(payloadTmp, dsbc)
                }
            }

            // Support accounting of slowBuild scenario outcomes
            if (true) { // scoping
                Closure payloadTmp = payload
                payload = {
                    this.runParstagePayloadWithAccounting(payloadTmp, dsbc, stageName, sbName,
                        rememberClones, stashName, badgeImageDSBCcaughtException)
                }
            }

            // Note: non-declarative pipeline syntax inside the generated stages
            // in particular, no steps{}. Note that most of our builds require a
            // build agent, usually a specific one, to run some programs in that
            // OS. For generality there is a case for no-node mode, but that may
            // only call pipeline steps (schedule a build, maybe analyze, etc.)
            String parstageName = null
            Closure parstageCode = null
            if (dsbc.requiresBuildNode) {
                if (Utils.isStringNotEmpty(dsbc.buildLabelExpression)) {
                    parstageName = "WITHAGENT: " + stageName + sbName
                    //parstageName = "NODEWRAP: " + stageName + sbName
                    parstageCode = generateParstageWithAgentBLE(script, dsbc, stageName, sbName, payload)
                } else {
                    parstageName = "WITHAGENT-ANON: " + stageName + sbName
                    //parstageName = "NODEWRAP-ANON: " + stageName + sbName
                    parstageCode = generateParstageWithAgentAnon(script, dsbc, stageName, sbName, payload)
                }
            } else {
                // no "${dsbc.buildLabelExpression}" - so runs on job's
                // default node, if any (or fails if none is set and is needed)
                parstageName = "NO-NODE: " + stageName + sbName
                parstageCode = generateParstageWithoutAgent(script, dsbc, stageName, sbName, payload)
            } // if got agent-label

            // Further parstageCode wrapper which looks at dsbc.dsbcResultInterim
            // and reschedules the earlier payload if the error seems retryable.
            // TODO: May need more work in pipeline accounting code to agree
            // that all build scenarios succeeded in the end, even if we ran
            // more than 100% of originally planned job.
            if (true) { // scoping
                Closure parstageCodeTmp = parstageCode
                parstageCode = {
                    this.runParstageWithRetry(parstageCodeTmp, dsbc, stageName, sbName,
                        matrixTag, stashName)
                } // new parstageCode
            }

            // record the new parallelStages[] entry
            parallelStages << [parstageName, parstageCode, dsbc]
        }

        return parallelStages
    } // generateBuildParallelStages()

    private Object runParstageWithFailFast(Closure payloadTmp,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName) {
        // We allow the setting change to take effect at run-time,
        // e.g. to generate the parallels and to configure the
        // "parent" dynamatrix failFast field in any order.
        // So this is not a conditional redefinition of payload
        // (which for some reason did not work anyway), but an
        // "always redefined" conditional way to run the payload.
        if (dsbc.thisDynamatrix?.failFast) {
            if (dsbc.thisDynamatrix?.mustAbort || !(script?.currentBuild?.result in [null, 'SUCCESS'])) {
                script.echo "Aborting single build scenario for stage '${stageName}' due to raised mustAbort flag or known build failure elsewhere"
                if (this.shouldDebugTrace())
                    script.echo "countStagesIncrement(): ABORTED_SAFE: failFast + mustAbort"
                dsbc.thisDynamatrix?.countStagesIncrement('ABORTED_SAFE', stageName + sbName)
                dsbc.dsbcResultInterim = 'ABORTED_SAFE'
                throw new FlowInterruptedException(Result.NOT_BUILT)

                //script?.currentBuild?.result = 'ABORTED'
                //throw new FlowInterruptedException(Result.ABORTED)
            }

            try {
                Object payloadRes = payloadTmp()
                if (!(script?.currentBuild?.result in [null, 'SUCCESS'])) {
                    script.echo "Raising mustAbort flag to prevent build scenarios which did not yet start from starting, fault detected after stage '${stageName}': current build result is now at best ${script?.currentBuild?.result}"
                    dsbc.thisDynamatrix?.mustAbort = true
                    // mangle payloadRes ?
                }
                return payloadRes
            } catch (Exception ex) {
                boolean retryable = Utils.isRetryableException(ex)
                script.echo "Fail-fast handling exception in stage '${stageName}': ${ex.toString()}" +
                    (retryable ? '; allowing the cell retry before aborting other scenarios' : '; raising mustAbort to prevent scenarios which did not yet start')
                if (!retryable) {
                    dsbc.thisDynamatrix?.mustAbort = true
                }
                throw ex
            }
        }
        return payloadTmp()
    }

    private Object runParstageWithStageTimeout(Closure payloadTmp,
            DynamatrixSingleBuildConfig dsbc) {
        Throwable caught = null
        try {
            script.timeout(dsbc.stageTimeoutSettings) {
                payloadTmp()
            }
        } catch (FlowInterruptedException fie) {
            if (fie.getCauses()?.any { cause ->
                cause?.getClass()?.getName() == 'org.jenkinsci.plugins.workflow.steps.TimeoutStepExecution$ExceededTimeout'
            }) {
                dsbc.dsbcResultInterim = 'AGENT_TIMEOUT'
            }
            caught = fie
            // will re-throw for other wraps to handle and account this
        } catch (Throwable t) {
            caught = t
        }
        if (caught) throw caught
        return null
    }

    private Object runParstagePayloadWithAccounting(Closure payloadTmp,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            Boolean rememberClones, String stashName, String badgeImageDSBCcaughtException) {
        dsbc.startNewAttempt()
        if (dsbc.dsbcResultInterim == null) {
            dsbc.thisDynamatrix?.countStagesIncrement('STARTED', stageName + sbName)
        } else {
            String msgRestart = "[WARNING] Re-starting " +
                "DSBC requested for stage '" + stageName + sbName +
                "' which ended with '${dsbc.dsbcResultInterim}' " +
                "on a previous attempt"
            this.script.echo msgRestart
            if (this.enableDebugSysprint) System.out.println("[${this.script?.env?.BUILD_TAG}] " + msgRestart)
            this.createSummary(msgRestart, null, "${dsbc.objectID}-restarted-${dsbc.startCount}")
            dsbc.thisDynamatrix?.countStagesIncrement('RESTARTED', stageName + sbName)
            dsbc.dsbcResultInterim = null
        }

        // Create or update the yellow-box (badge) report when beginning a matrix cell
        dsbc.thisDynamatrix?.updateProgressBadge(false, rememberClones)
        try {
            Object payloadRes = payloadTmp()
            if (this.shouldDebugTrace())
                this.script?.echo "countStagesIncrement(): some verdict after payload, no exception"
            if (dsbc.dsbcResult != null) {
                dsbc.thisDynamatrix?.countStagesIncrement(dsbc.dsbcResult, stageName + sbName)
                dsbc.dsbcResultInterim = dsbc.dsbcResult.toString()
            } else {
                if (dsbc.thisDynamatrix?.@trackStageResults?.containsKey(stageName)
                &&  dsbc.thisDynamatrix?.@trackStageResults[stageName] != null
                ) {
                    dsbc.thisDynamatrix?.countStagesIncrement(dsbc.thisDynamatrix?.@trackStageResults[stageName], stageName + sbName)
                    dsbc.dsbcResultInterim = dsbc.thisDynamatrix?.@trackStageResults[stageName]
                } else {
                    dsbc.thisDynamatrix?.countStagesIncrement('SUCCESS', stageName + sbName)
                    dsbc.dsbcResultInterim = 'SUCCESS'
                }
            }
            dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
            return payloadRes

            // NOTE: Lots of exception parsers follow, to see if we have a
            // retryable AGENT_DISCONNECTED situation, or something more severe.
            // Keep matched strings in sync with Utils.isRetryableException()
            // which is used by e.g. shellcheck() stages to evaluate whether
            // to bail out with catchError() quickly or not.
        } catch (FlowInterruptedException fex) {
            this.handleFlowInterruptedException(fex, dsbc, stageName, sbName)
        } catch (AbortException hexA) {
            this.handleAbortException(hexA, dsbc, stageName, sbName,
                badgeImageDSBCcaughtException)
        } catch (RequestAbortedException rae) {
            this.handleRequestAbortedException(rae, dsbc, stageName, sbName,
                badgeImageDSBCcaughtException)
        } catch (RemotingSystemException rse) {
            this.handleRemotingSystemException(rse, dsbc, stageName, sbName,
                badgeImageDSBCcaughtException)
        } catch (IOException | ProxyException | AgentOfflineException /* | java.nio.file.DirectoryNotEmptyException | jenkins.util.io.CompositeIOException */ jioe) {
            this.handleAgentIoException(jioe, dsbc, stageName, sbName,
                badgeImageDSBCcaughtException)
        } catch (InterruptedException jlie) {
            this.handleInterruptedException(jlie, dsbc, stageName, sbName,
                badgeImageDSBCcaughtException)
        } catch (GitException gex) {
            this.handleGitException(gex, dsbc, stageName, sbName,
                badgeImageDSBCcaughtException)
        } catch (Throwable t) {
            this.handleUnhandledBuildException(t, dsbc, stageName, sbName,
                rememberClones, badgeImageDSBCcaughtException)
        } finally {
            // Also update after ending a matrix cell, successfully or not
            if (dsbc.thisDynamatrix) {
                dsbc.thisDynamatrix.updateProgressBadge(false, rememberClones)
                if (dsbc.thisDynamatrix.reportPrefixCountStagesExpected != null) {
                    this.script.infra.reportGithubStageStatus(stashName,
                        dsbc.thisDynamatrix.reportPrefixCountStagesExpected + ": " +
                        dsbc.thisDynamatrix.toStringStageCountBestEffort().replaceAll("countStages", ""),
                        "PENDING",
                        this.dynamatrixGithubNotificationContext)
                }
            }
        }
    }

    private void runParstageWithRetry(Closure parstageCodeTmp,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String matrixTag, String stashName) {
        boolean parstageCompleted = false
        while (!parstageCompleted) {
            try {
                if (this.enableDebugSysprint)
                  System.err.println("[${this.script?.env?.BUILD_TAG}] " +
                    "[DEBUG]: DSBC requested " +
                    "for stage '${stageName}'" + sbName +
                    " starting...")

                parstageCodeTmp()
                // We might throw above, if not - handle the graceful end of stage here:

                if (this.enableDebugSysprint)
                  System.err.println("[${this.script?.env?.BUILD_TAG}] " +
                    "[DEBUG]: DSBC requested " +
                    "for stage '${stageName}'" + sbName +
                    " finished with verdict " +
                    "'${dsbc.dsbcResultInterim}'")

                // might still be failed, just not re-thrown:
                switch (dsbc.dsbcResultInterim) {
                    case [null, 'SUCCESS', 'STARTED', 'RESTARTED', 'COMPLETED', 'ABORTED_SAFE']:
                        if (true) { // scoping
                            // Calculated above in this method.
                            // Or try variant from buildMatrixCellCI:
                            String MATRIX_TAG = Utils.prepare_MATRIX_TAG(matrixTag, stageName)
                            String buildType = this.getBuildTypeFromGHNContext()
                            String msg = "'${buildType}' stage for ${MATRIX_TAG} passed after re-run: ${dsbc.dsbcResultInterim}"
                            // Only actually report if this context was previously
                            // known by GitHub (as any state)
                            this.script.infra.updateGithubStageStatus(stashName,
                                msg, 'SUCCESS', "${this.dynamatrixGithubNotificationContext}/${MATRIX_TAG}",
                                null //dsbc.getLatestDsbcResultLogUrl()
                            )
                        }
                        parstageCompleted = true
                        break

                    case ['FAILURE', 'UNSTABLE', 'ABORTED', 'NOT_BUILT']:
                        if (true) { // scoping
                            // Calculated above in this method.
                            // Or try variant from buildMatrixCellCI:
                            String MATRIX_TAG = Utils.prepare_MATRIX_TAG(matrixTag, stageName)

                            String buildType = this.getBuildTypeFromGHNContext()
                            String msg = "'${buildType}' stage for ${MATRIX_TAG} did not pass: ${dsbc.dsbcResultInterim}"
                            this.script.infra.reportGithubStageStatus(stashName,
                                    msg,
                                    (/*Utils.isRetryableException(XXXXX) ? 'PENDING' : */'FAILURE'),
                                    "${this.dynamatrixGithubNotificationContext}/${MATRIX_TAG}",
                                    dsbc.getLatestDsbcResultLogUrl())
                            parstageCompleted = true
                        }
                        break

                    case ['AGENT_DISCONNECTED', 'AGENT_TIMEOUT', 'UNKNOWN']:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished with a verdict classified as " +
                            "'${dsbc.dsbcResultInterim}' - " +
                            "will re-schedule"
                        // continue to loop
                        break

                    default:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished with unclassified verdict " +
                            "'${dsbc.dsbcResultInterim}' - " +
                            "will re-schedule"
                        // continue to loop
                        break
                }
            } catch (Throwable t) {
                if (this.enableDebugSysprint)
                  System.err.println("[${this.script?.env?.BUILD_TAG}] " +
                    "[DEBUG]: DSBC requested " +
                    "for stage '${stageName}'" + sbName +
                    " finished with verdict " +
                    "'${dsbc.dsbcResultInterim}'" +
                    "; a Throwable was caught: ${Utils.castString(t)}")

                String MATRIX_TAG = Utils.prepare_MATRIX_TAG(matrixTag, stageName)

                switch (dsbc.dsbcResultInterim) {
                    case [null, 'SUCCESS', 'FAILURE', 'UNSTABLE', 'ABORTED', 'NOT_BUILT']:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished with standard verdict " +
                            "'${dsbc.dsbcResultInterim}' but a " +
                            "Throwable was caught: ${Utils.castString(t)}"

                        if (!(dsbc.dsbcResultInterim in [null, 'SUCCESS'])
                            && !this.isRetryableFailureAttempt(dsbc, t)
                        ) {
                            // Retryable: are shellcheck retried faults in this reporting category or above?
                            try {
                                String buildType = this.getBuildTypeFromGHNContext()
                                this.script.infra.reportGithubStageStatus(stashName,
                                    "'${buildType}' stage for ${MATRIX_TAG} did not pass: ${dsbc.dsbcResultInterim}",
                                    'FAILURE', "${this.dynamatrixGithubNotificationContext}/${MATRIX_TAG}",
                                    dsbc.getLatestDsbcResultLogUrl())
                            } catch (Throwable tt) {
                                this.script.echo "[DEBUG]: reportGithubStageStatus() failed with: ${tt}"
                            }
                        }

                        if (dsbc.dsbcResultInterim == null
                            && t instanceof org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
                        ) {
                            this.script.echo "[DEBUG]: Considering this stage deliberately aborted by script (e.g. timeout) or admin (e.g. obsoleted source)"
                            dsbc.dsbcResultInterim = 'ABORTED'
                        }

                        if (t instanceof org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
                            && dsbc.dsbcResultInterim == 'ABORTED'
                        ) {
                            // Do not swallow an explicit cancellation; let Jenkins abort the parallel branches/build.
                            throw t
                        }

                        parstageCompleted = true
                        break

                    case ['STARTED', 'RESTARTED', 'COMPLETED', 'ABORTED_SAFE',
                          'hudson.remoting.RequestAbortedException',
                          'hudson.remoting.RemotingSystemException',
                          'java.io.IOException',
                          'java.lang.InterruptedException'
                         ]:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished somehow with unexpected verdict " +
                            "'${dsbc.dsbcResultInterim}' and a " +
                            "Throwable was caught: ${Utils.castString(t)}"

                        if (!(dsbc.dsbcResultInterim in ['STARTED', 'RESTARTED', 'COMPLETED', 'ABORTED_SAFE'])
                            && !this.isRetryableFailureAttempt(dsbc, t)
                        ) {
                            try {
                                String buildType = this.getBuildTypeFromGHNContext()
                                this.script.infra.reportGithubStageStatus(stashName,
                                    "'${buildType}' stage for ${MATRIX_TAG} finished somehow " +
                                    "with unexpected verdict: ${dsbc.dsbcResultInterim}",
                                    'FAILURE', "${this.dynamatrixGithubNotificationContext}/${MATRIX_TAG}",
                                    dsbc.getLatestDsbcResultLogUrl())
                            } catch (Throwable tt) {
                                this.script.echo "[DEBUG]: reportGithubStageStatus() failed with: ${tt}"
                            }
                        }

                        parstageCompleted = true
                        break

                    case ['hudson.AbortException']:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished with abortion verdict " +
                            "'${dsbc.dsbcResultInterim}' and a " +
                            "Throwable was caught: ${Utils.castString(t)}"

                        if (!this.isRetryableFailureAttempt(dsbc, t)) {
                            try {
                                String buildType = this.getBuildTypeFromGHNContext()
                                this.script.infra.reportGithubStageStatus(stashName,
                                    "'${buildType}' stage for ${MATRIX_TAG} finished " +
                                    "with abortion verdict: ${dsbc.dsbcResultInterim}",
                                    'FAILURE', "${this.dynamatrixGithubNotificationContext}/${MATRIX_TAG}",
                                    dsbc.getLatestDsbcResultLogUrl())
                            } catch (Throwable tt) {
                                this.script.echo "[DEBUG]: reportGithubStageStatus() failed with: ${tt}"
                            }
                        }

                        parstageCompleted = true
                        break

                    case ['AGENT_DISCONNECTED', 'AGENT_TIMEOUT', 'UNKNOWN']:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished with a verdict classified as " +
                            "'${dsbc.dsbcResultInterim}' - " +
                            "will re-schedule"
                        // continue to loop
                        break

                    default:
                        this.script.echo "[DEBUG]: DSBC requested " +
                            "for stage '${stageName}'" + sbName +
                            " finished with unclassified verdict " +
                            "'${dsbc.dsbcResultInterim}' - " +
                            "aborting the stage-running loop; a " +
                            "Throwable was caught: ${Utils.castString(t)}"

                        if (!this.isRetryableFailureAttempt(dsbc, t)) {
                            try {
                                String buildType = this.getBuildTypeFromGHNContext()
                                this.script.infra.reportGithubStageStatus(stashName,
                                    "'${buildType}' stage for ${MATRIX_TAG} finished " +
                                    "with unclassified verdict: ${dsbc.dsbcResultInterim}",
                                    'FAILURE', "${this.dynamatrixGithubNotificationContext}/${MATRIX_TAG}",
                                    dsbc.getLatestDsbcResultLogUrl())
                            } catch (Throwable tt) {
                                this.script.echo "[DEBUG]: reportGithubStageStatus() failed with: ${tt}"
                            }
                        }

                        // DO NOT continue to loop
                        parstageCompleted = true
                        // Forward the diagnosis to Jenkins
                        throw t
                        break
                } // switch
            } // catch

            if (!parstageCompleted) {
                // even if we would loop, not too intensively please
                this.script.sleep(10)
            }
        } // while
    }

    private boolean isRetryableFailureAttempt(DynamatrixSingleBuildConfig dsbc, Throwable t) {
        return (dsbc?.dsbcResultInterim in ['AGENT_DISCONNECTED', 'AGENT_TIMEOUT']) ||
            Utils.isRetryableException(t)
    }

    private void handleFlowInterruptedException(FlowInterruptedException fex,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName) {
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (Utils.isStringNotEmpty(dsbc.dsbcResultInterim)
        &&  (Utils.isMapNotEmpty(dsbc.stageTimeoutSettings)
             || dsbc.dsbcResultInterim == 'ABORTED_SAFE')
        ) {
            // Can be our stageTimeoutSettings handler, not an abortion
            if (dsbc.dsbcResultInterim != 'ABORTED_SAFE') {
                if (this.shouldDebugTrace())
                    this.script?.echo "countStagesIncrement(): some verdict after payload, with exception: fex#1"
                dsbc.thisDynamatrix?.countStagesIncrement(dsbc.dsbcResultInterim, stageName + sbName)
            }
        } else {
            if (fex == null) {
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
                dsbc.dsbcResultInterim = 'UNKNOWN'
            } else {
                String fexres = fex.getResult()
                if (fexres == null) {
                    fexres = 'SUCCESS'
                } else {
                    StringWriter errors = new StringWriter()
                    fex.printStackTrace(new PrintWriter(errors))
                    if (errors.toString().contains("RemovedNodeListener")
                     || fex.getMessage() ==~ /.*(Timeout waiting for agent to come back).*/
                    ) {
                        // at org.jenkinsci.plugins.workflow.support.steps.ExecutorStepExecution$RemovedNodeListener.lambda$onDeleted$3(ExecutorStepExecution.java:288)
                        fexres = 'AGENT_DISCONNECTED'
                    }
                }

                if (this.shouldDebugTrace())
                    this.script?.echo "countStagesIncrement(): some verdict after payload, with exception: fex#2"
                dsbc.thisDynamatrix?.countStagesIncrement(fexres, stageName + sbName)
                dsbc.dsbcResultInterim = fexres
            }
        }
        this.printStackTraceStderrOptional(fex, dsbc, stageName, sbName)
        throw fex
    }

    private void handleAbortException(AbortException hexA,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String badgeImageDSBCcaughtException) {
        // This is thrown by steps like "error" and "unstable" (both)
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (this.shouldDebugTrace())
            this.script?.echo "countStagesIncrement(): some verdict after payload, with exception: hexA"
        if (dsbc.dsbcResult != null) {
            dsbc.thisDynamatrix?.countStagesIncrement(dsbc.dsbcResult, stageName + sbName)
            dsbc.dsbcResultInterim = dsbc.dsbcResult.toString()
        } else {
            if (hexA == null) {
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
                dsbc.dsbcResultInterim = 'UNKNOWN'
            } else {
                // Involve localization?..
                // See also "failureLogs" preparation in buildMatrixCellCI
                switch (hexA.toString().replaceAll('\n', ';')) {
                    case ~/.*ciWrapSh: agent connection problem.*/ :
                        // Thrown by/via our vars/sh.groovy step:
                        // networking faults - something to retry
                        // (hopefully with another agent, or after
                        // this one's SSH etc. self-heals):
                        dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                        dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
                        break

                    case ~/.*buildMatrixCell: workspace problem.*/ :
                    case ~/.*buildMatrixCell: memory problem.*/ :
                    case ~/.*No space left on device.*/ :
                        dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                        dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
                        break

                    case ~/.*buildMatrixCell: scripting problem.*/ :
                        dsbc.thisDynamatrix?.countStagesIncrement('FAILURE', stageName + sbName)
                        dsbc.dsbcResultInterim = 'FAILURE'
                        break

                    // legacy fallback
                    case ~/.*(missing workspace|object directory .* does not exist|check .git\/objects\/info\/alternates|(spawn|fork|exec).*Resource temporarily unavailable).*/ :
                        // For now treat these SCM or workspace
                        // instantiation issues similar to
                        // networking faults - something to retry:
                        dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                        dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
                        break

                    // legacy fallback
                    case ~/.*Error (fetching|cloning) remote repo.*/ :
                        // For now treat these SCM issues similar to
                        // networking faults - something to retry:
                        dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                        dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
                        break

                    // legacy fallback
                    case ~/.*bin\/\\S+: cannot open : No such file or directory.*/ :
                        // in practice FreeBSD agent tends to do this
                        // (with various programs, often `/bin/sh`)
                        // when makefile variables for source/target
                        // files resolve into empty strings, so not
                        // 'AGENT_DISCONNECTED' but a 'FAILURE' here:
                        dsbc.thisDynamatrix?.countStagesIncrement('FAILURE', stageName + sbName)
                        dsbc.dsbcResultInterim = 'FAILURE'
                        break

                    case ~/.*script returned exit code [^0].*/ :
                        dsbc.thisDynamatrix?.countStagesIncrement('FAILURE', stageName + sbName)
                        dsbc.dsbcResultInterim = 'FAILURE'
                        break

                    default:
                        String hexAres = "hudson.AbortException: " +
                            "Message: " + hexA.getMessage() +
                            "; Cause: " + hexA.getCause() +
                            "; toString: " + hexA.toString()
                        dsbc.thisDynamatrix?.countStagesIncrement('FAILURE', stageName + sbName) // could be unstable, learn how to differentiate?
                        dsbc.dsbcResultInterim = 'hudson.AbortException'

                        String msgEx =
                            "A DSBC stage running on node " +
                            "'${this.script.env?.NODE_NAME}' requested " +
                            "for stage '${stageName}'" + sbName +
                            " completed with an exception:\n" +
                            hexAres

                        if (dsbc.enableDebugTraceFailures) {
                            dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-FAILURE: ' + hexAres, stageName + sbName) // for debug
                            StringWriter errors = new StringWriter()
                            hexA.printStackTrace(new PrintWriter(errors))
                            this.script.echo "[DEBUG] " + msgEx +
                                "\nDetailed trace: " + errors.toString()
                        } else {
                            this.script.echo "[ERROR] " + msgEx
                        }

                        this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
                        break
                }
            }
        }
        this.printStackTraceStderrOptional(hexA, dsbc, stageName, sbName)
        throw hexA
    }

    private void handleRequestAbortedException(RequestAbortedException rae,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String badgeImageDSBCcaughtException) {
        // https://javadoc.jenkins.io/component/remoting/hudson/remoting/RequestAbortedException.html
        // > Signals that the communication is aborted and thus
        // > the pending Request will never recover its Response.
        // hudson.remoting.RequestAbortedException: java.io.IOException:
        // Unexpected termination of the channel
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (rae == null) {
            dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
            dsbc.dsbcResultInterim = 'UNKNOWN'
        } else {
            // Involve localization?..
            // Note we seek some of these strings in IOException as well, just to cover more bases.
            if (rae.toString() ==~ /.*(Unexpected termination of the channel|java.nio.channels.ClosedChannelException|hudson.remoting.ProxyException|hudson.remoting.RequestAbortedException|hudson.remoting.Channel.close|hudson.slaves.SlaveComputer.closeChannel|hudson.remoting.Channel.terminate|hudson.remoting.Request.abort).*/
            ) {
                dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
            } else {
                String raeRes = "hudson.remoting.RequestAbortedException: " +
                    "Message: " + rae.getMessage() +
                    "; Cause: " + rae.getCause() +
                    "; toString: " + rae.toString()
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName) // FAILURE technically, but one we could not classify exactly
                dsbc.dsbcResultInterim = 'hudson.remoting.RequestAbortedException'

                String msgEx =
                    "A DSBC stage running on node " +
                    "'${this.script.env?.NODE_NAME}' requested " +
                    "for stage '${stageName}'" + sbName +
                    " completed with an exception:\n" +
                    raeRes

                if (dsbc.enableDebugTraceFailures) {
                    dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-UNKNOWN: ' + raeRes, stageName + sbName) // for debug
                    StringWriter errors = new StringWriter()
                    rae.printStackTrace(new PrintWriter(errors))
                    this.script.echo "[DEBUG] " + msgEx +
                        "\nDetailed trace: " + errors.toString()
                } else {
                    this.script.echo "[ERROR] " + msgEx
                }

                this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
            }
        }
        this.printStackTraceStderrOptional(rae, dsbc, stageName, sbName)
        throw rae
    }

    private void handleRemotingSystemException(RemotingSystemException rse,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String badgeImageDSBCcaughtException) {
        // Tends to happen with networking lags or agent crash, e.g.:
        //   hudson.remoting.RemotingSystemException:
        //   java.io.IOException: SSH channel is closed
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (rse == null) {
            dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
            dsbc.dsbcResultInterim = 'UNKNOWN'
        } else {
            // Involve localization?..
            // Note we seek some of these strings in IOException as well, just to cover more bases.
            if (rse.toString() ==~ /.*(Unexpected termination of the channel|java.nio.channels.ClosedChannelException|hudson.remoting.ProxyException|hudson.remoting.RequestAbortedException|hudson.remoting.Channel.close|hudson.slaves.SlaveComputer.closeChannel|hudson.remoting.Channel.terminate|hudson.remoting.Request.abort).*/
            ) {
                dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
            } else {
                String rseRes = "hudson.remoting.RemotingSystemException: " +
                    "Message: " + rse.getMessage() +
                    "; Cause: " + rse.getCause() +
                    "; toString: " + rse.toString()
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName) // FAILURE technically, but one we could not classify exactly
                dsbc.dsbcResultInterim = 'hudson.remoting.RemotingSystemException'

                String msgEx =
                    "A DSBC stage running on node " +
                    "'${this.script.env?.NODE_NAME}' requested " +
                    "for stage '${stageName}'" + sbName +
                    " completed with an exception:\n" +
                    rseRes

                if (dsbc.enableDebugTraceFailures) {
                    dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-UNKNOWN: ' + rseRes, stageName + sbName) // for debug
                    StringWriter errors = new StringWriter()
                    rse.printStackTrace(new PrintWriter(errors))
                    this.script.echo "[DEBUG] " + msgEx +
                        "\nDetailed trace: " + errors.toString()
                } else {
                    this.script.echo "[ERROR] " + msgEx
                }

                this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
            }
        }
        this.printStackTraceStderrOptional(rse, dsbc, stageName, sbName)
        throw rse
    }

    private void handleAgentIoException(Throwable jioe,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String badgeImageDSBCcaughtException) {
        // Tends to happen with networking lags or agent crash, e.g.:
        //   java.io.IOException: Unable to create live FilePath for agentName
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (jioe == null) {
            dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
            dsbc.dsbcResultInterim = 'UNKNOWN'
        } else {
            // Involve localization?..
            // Note we seek some of these strings in other Exceptions above as well, just to cover more bases.
            if (Utils.isRetryableException(jioe)
                || jioe.toString() ==~ /.*(Unable to create live FilePath for|No space left on device|Unable to remove directory|Unable to delete|Stale NFS file handle|was marked offline|Unable to retrieve node for workspace|Connection was broken|ChannelClosedException|ClosedChannelException|The channel is closing down or has closed down|Agent was removed|Node is being removed|Unexpected termination of the channel|ProxyException|RequestAbortedException|Channel.close|SlaveComputer.closeChannel|Channel.terminate|Request.abort|DirectoryNotEmptyException|CompositeIOException|DirectoryIteratorException|FileSystemException).*/
            ) {
                // Note: "No space left" is not exactly a disconnection, but is
                // a cause to retry the stage on another agent (or even same one
                // after someone else cleans up) rather than fail the build.
                // As for "live FilePath", this can mean a Remoting (comms) error.
                // Per https://github.com/jenkinsci/workflow-durable-task-step-plugin/blob/master/src/main/java/org/jenkinsci/plugins/workflow/support/steps/FilePathDynamicContext.java
                // in this case Jenkins would terminate the build agent connection
                dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
                // TOTHINK: Raise some alert about disk space?
                //  Where/how is best to notify about that?
            } else {
                String jioeRes = "java.io.IOException: " +
                    "Message: " + jioe.getMessage() +
                    "; Cause: " + jioe.getCause() +
                    "; toString: " + jioe.toString()
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName) // FAILURE technically, but one we could not classify exactly
                dsbc.dsbcResultInterim = 'java.io.IOException'

                String msgEx =
                    "A DSBC stage running on node " +
                    "'${this.script.env?.NODE_NAME}' requested " +
                    "for stage '${stageName}'" + sbName +
                    " completed with an exception:\n" +
                    jioeRes

                if (dsbc.enableDebugTraceFailures) {
                    dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-UNKNOWN: ' + jioeRes, stageName + sbName) // for debug
                    StringWriter errors = new StringWriter()
                    jioe.printStackTrace(new PrintWriter(errors))
                    this.script.echo "[DEBUG] " + msgEx +
                        "\nDetailed trace: " + errors.toString()
                } else {
                    this.script.echo "[ERROR] " + msgEx
                }

                this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
            }
        }
        this.printStackTraceStderrOptional(jioe, dsbc, stageName, sbName)
        throw jioe
    }

    private void handleInterruptedException(InterruptedException jlie,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String badgeImageDSBCcaughtException) {
        // Tends to happen if e.g. Jenkins restarted during build
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (jlie == null) {
            dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
            dsbc.dsbcResultInterim = 'UNKNOWN'
        } else {
            // Involve localization?..
            if (jlie.toString() ==~ /.*(Unexpected termination of the channel|Cannot contact .*: java.lang.InterruptedException|java.nio.channels.ClosedChannelException).*/
                || Utils.isRemotingInterruptionDuringDurableTaskSetup(jlie)
            ) {
                dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
            } else {
                String jlieRes = "java.lang.InterruptedException: " +
                    "Message: " + jlie.getMessage() +
                    "; Cause: " + jlie.getCause() +
                    "; toString: " + jlie.toString()
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName) // FAILURE technically, but one we could not classify exactly
                dsbc.dsbcResultInterim = 'java.lang.InterruptedException'

                String msgEx =
                    "A DSBC stage running on node " +
                    "'${this.script.env?.NODE_NAME}' requested " +
                    "for stage '${stageName}'" + sbName +
                    " completed with an exception:\n" +
                    jlieRes

                if (dsbc.enableDebugTraceFailures) {
                    dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-UNKNOWN: ' + jlieRes, stageName + sbName) // for debug
                    StringWriter errors = new StringWriter()
                    jlie.printStackTrace(new PrintWriter(errors))
                    this.script.echo "[DEBUG] " + msgEx +
                        "\nDetailed trace: " + errors.toString()
                } else {
                    this.script.echo "[ERROR] " + msgEx
                }

                this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
            }
        }
        this.printStackTraceStderrOptional(jlie, dsbc, stageName, sbName)
        throw jlie
    }

    private void handleGitException(GitException gex,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            String badgeImageDSBCcaughtException) {
        // DNS unavailable, agent out of disk space
        // see also https://github.com/networkupstools/jenkins-dynamatrix/issues/19 about evil force-pushes
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (gex == null) {
            dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName)
            dsbc.dsbcResultInterim = 'UNKNOWN'
        } else {
            // Involve localization?..
            // Note we seek some of these strings in other Exceptions above as well, just to cover more bases.
            if (gex.toString() ==~ /.*(Unable to create live FilePath for|No space left on device|Could not resolve host).*/
            ) {
                // Note: "No space left" is not exactly a disconnection, but is
                // a cause to retry the stage on another agent (or even same one
                // after someone else cleans up) rather than fail the build.
                // As for "live FilePath", this can mean a Remoting (comms) error,
                // probably not seen in this stack trace - but just in case...
                // Per https://github.com/jenkinsci/workflow-durable-task-step-plugin/blob/master/src/main/java/org/jenkinsci/plugins/workflow/support/steps/FilePathDynamicContext.java
                // in this case Jenkins would terminate the build agent connection
                dsbc.thisDynamatrix?.countStagesIncrement('AGENT_DISCONNECTED', stageName + sbName)
                dsbc.dsbcResultInterim = 'AGENT_DISCONNECTED'
                // TOTHINK: Raise some alert about disk space?
                //  Where/how is best to notify about that?
            } else {
                String gexRes = "java.io.IOException: " +
                    "Message: " + gex.getMessage() +
                    "; Cause: " + gex.getCause() +
                    "; toString: " + gex.toString()
                dsbc.thisDynamatrix?.countStagesIncrement('UNKNOWN', stageName + sbName) // FAILURE technically, but one we could not classify exactly
                dsbc.dsbcResultInterim = 'java.io.IOException'

                String msgEx =
                    "A DSBC stage running on node " +
                    "'${this.script.env?.NODE_NAME}' requested " +
                    "for stage '${stageName}'" + sbName +
                    " completed with an exception:\n" +
                    gexRes

                if (dsbc.enableDebugTraceFailures) {
                    dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-UNKNOWN: ' + gexRes, stageName + sbName) // for debug
                    StringWriter errors = new StringWriter()
                    gex.printStackTrace(new PrintWriter(errors))
                    this.script.echo "[DEBUG] " + msgEx +
                        "\nDetailed trace: " + errors.toString()
                } else {
                    this.script.echo "[ERROR] " + msgEx
                }

                this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
            }
        }
        this.printStackTraceStderrOptional(gex, dsbc, stageName, sbName)
        throw gex
    }

    /** Handle exceptions not matched by the stage-specific catch clauses. */
    private void handleUnhandledBuildException(Throwable t,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName,
            Boolean rememberClones, String badgeImageDSBCcaughtException) {
        // This exception may mean or not mean a retryable build failure:
        String retryableVerdict = Utils.retryableExceptionVerdict(t)

        // This attempt has definitely completed, successfully or not.
        dsbc.thisDynamatrix?.countStagesIncrement('COMPLETED', stageName + sbName)
        if (retryableVerdict != null) {
            // Something known after all, not a DEBUG-EXC-UNKNOWN:
            dsbc.thisDynamatrix?.countStagesIncrement(retryableVerdict, stageName + sbName)
            dsbc.dsbcResultInterim = retryableVerdict
            script.echo "[WARNING] A DSBC stage running on node " +
                "'${script.env?.NODE_NAME}' requested for stage '${stageName}'" + sbName +
                " threw a retryable exception and was classified as ${retryableVerdict}: " +
                Utils.castString(t)
        } else {
            // No idea what happened (that's for devops to research), but this
            // stage has definitely completed, and not in a successful fashion....
            dsbc.thisDynamatrix?.countStagesIncrement('DEBUG-EXC-UNKNOWN: ' + Utils.castString(t), stageName + sbName)
            dsbc.thisDynamatrix?.countStagesIncrement('FAILURE', stageName + sbName)

            // FIXME? Keep the report here (another in finally) for good measure?
            dsbc.thisDynamatrix?.updateProgressBadge(false, rememberClones)
            dsbc.dsbcResultInterim = 'Throwable'

            String tRes = "Got a Throwable not classified specifically: " +
                "Message: " + t.getMessage() +
                "; Cause: " + t.getCause() +
                "; toString: " + Utils.castString(t)

            def msgEx =
                "[DEBUG] A DSBC stage running on node " +
                "'${script.env?.NODE_NAME}' requested " +
                "for stage '${stageName}'" + sbName +
                " completed with an exception:\n" +
                tRes

            if (dsbc.enableDebugTraceFailures) {
                StringWriter errors = new StringWriter()
                t.printStackTrace(new PrintWriter(errors))
                script.echo "[DEBUG] " + msgEx +
                    "\nDetailed trace: " + errors.toString()
            } else {
                script.echo "[ERROR] " + msgEx
            }

            this.createSummary(msgEx, badgeImageDSBCcaughtException, "${dsbc.objectID}-exception-${dsbc.startCount}")
        }

        this.printStackTraceStderrOptional(t, dsbc, stageName, sbName)
        throw t
    }

    private void printStackTraceStderrOptional(Throwable t,
            DynamatrixSingleBuildConfig dsbc, String stageName, String sbName) {
        if (enableDebugSysprint) {
            StringWriter errors = new StringWriter()
            t.printStackTrace(new PrintWriter(errors))
            System.err.println("[${script?.env?.BUILD_TAG}] " +
                "[DEBUG]: DSBC requested " +
                "for stage '${stageName}'" + sbName +
                " threw an exception and got interim " +
                "verdict '${dsbc.dsbcResultInterim}': " +
                errors.toString()
                )
        }
    }
}
