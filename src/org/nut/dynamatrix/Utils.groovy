package org.nut.dynamatrix;

import com.cloudbees.groovy.cps.NonCPS;
import org.nut.dynamatrix.DynamatrixSingleBuildConfig;
import org.nut.dynamatrix.UtilsCStd;
import hudson.model.Result;

/**
 * Various generic helpers to check or process our data.
 */
class Utils {
    public static final def classesStrings = [String, GString, org.codehaus.groovy.runtime.GStringImpl, java.lang.String]
    public static final def classesRegex = [java.util.regex.Pattern]
    public static final def classesStringOrRegex = classesStrings + classesRegex
    public static final def classesMaps = [Map, LinkedHashMap, HashMap]
    public static final def classesLists = [ArrayList, List, Set, TreeSet, LinkedHashSet, Object[]]
    public static final def classesClosures = [org.jenkinsci.plugins.workflow.cps.CpsClosure2, groovy.lang.Closure, Closure]

    @NonCPS
    public static boolean isString(def obj) {
        if (obj == null) return false;
        if (obj.getClass() in classesStrings) return true;
        if (obj instanceof String) return true;
        if (obj instanceof GString) return true;
        if (obj instanceof org.codehaus.groovy.runtime.GStringImpl) return true;
        return false;
    }

    @NonCPS
    public static boolean isRegex(def obj) {
        if (obj == null) return false;
        if (obj.getClass() in classesRegex) return true;
        if (obj instanceof java.util.regex.Pattern) return true;
        return false;
    }

    @NonCPS
    public static boolean isStringOrRegex(def obj) {
        if (obj == null) return false;
        if (isString(obj) || isRegex(obj)) return true;
        return false;
    }

    @NonCPS
    public static boolean isStringNotEmpty(def obj) {
        if (!isString(obj)) return false;
        if ("".equals(obj)) return false;
        return true;
    }

    @NonCPS
    public static boolean isStringOrRegexNotEmpty(def obj) {
        if (isString(obj)) {
            if ("".equals(obj)) return false;
            return true;
        }
        // No idea how to check for empty regex,
        // or more - if that makes sense :)
        return isRegex(obj)
    }

    @NonCPS
    public static boolean isMap(def obj) {
        if (obj == null) return false;
        if (obj.getClass() in classesMaps) return true;
        if (obj instanceof Map) return true;
        return false;
    }

    @NonCPS
    public static boolean isMapNotEmpty(def obj) {
        if (!isMap(obj)) return false;
        return (obj.size() > 0)
    }

    @NonCPS
    public static boolean isList(def obj) {
        if (obj == null) return false;
        if (obj.getClass() in classesLists) return true;
        if (obj instanceof Set) return true;
        if (obj instanceof List) return true;
        if (obj instanceof ArrayList) return true;
        if (obj instanceof Object[]) return true;
        return false;
    }

    @NonCPS
    public static boolean isListNotEmpty(def obj) {
        if (!isList(obj)) return false;
        return (obj.size() > 0)
    }

    @NonCPS
    public static boolean isNode(def obj) {
        if (obj == null) return false;
        if (obj.getClass() in [hudson.model.Node] || obj in hudson.model.Node) return true;
        if (obj instanceof hudson.model.Node) return true;
        return false;
    }

    @NonCPS
    public static boolean isClosure(def obj) {
        if (obj == null) return false;
        if (obj.getClass() in classesClosures) return true;
        if (obj in org.jenkinsci.plugins.workflow.cps.CpsClosure2) return true;
        if (obj in groovy.lang.Closure) return true;
        if (obj instanceof org.jenkinsci.plugins.workflow.cps.CpsClosure2) return true;
        if (obj instanceof groovy.lang.Closure) return true;
        return false;
    }

    @NonCPS
    public static boolean isClosureNotEmpty(def obj) {
        if (!isClosure(obj)) return false;
        return ( obj != {} )
    }

    /**
     * Recognize Jenkins remoting interruptions seen while Durable Task
     * gathers agent information or prepares its launch on an agent.
     */
    @NonCPS
    public static boolean isRemotingInterruptionDuringDurableTaskSetup(Throwable t) {
        /* Handle the following typical call stack which dies 5 minutes into
         * the wait below. We had several build cells aborted and not retried
         * before, they all started with "unhandled java.lang.InterruptedException"
         * and involved the same call stack for mkdirs in the Channel.call that
         * was last known to wait:
         *
         * Found unhandled java.lang.InterruptedException exception:
         *  java.base/java.lang.Object.wait0(Native Method)
         *   	java.base/java.lang.Object.wait(Object.java:366)
         *   	hudson.remoting.Request.call(Request.java:179)
         *   	hudson.remoting.Channel.call(Channel.java:1107)
         *   	hudson.FilePath.act(FilePath.java:1245)
         *   	hudson.FilePath.act(FilePath.java:1234)
         *   	hudson.FilePath.mkdirs(FilePath.java:1425)
         *   	PluginClassLoader for durable-task//org.jenkinsci.plugins.durabletask.FileMonitoringTask$FileMonitoringController.setupControlDir(FileMonitoringTask.java:309)
         *   	PluginClassLoader for durable-task//org.jenkinsci.plugins.durabletask.FileMonitoringTask$FileMonitoringController.<init>(FileMonitoringTask.java:297)
         *   	PluginClassLoader for durable-task//org.jenkinsci.plugins.durabletask.BourneShellScript$ShellController.<init>(BourneShellScript.java:290)
         *   	PluginClassLoader for durable-task//org.jenkinsci.plugins.durabletask.BourneShellScript.launchWithCookie(BourneShellScript.java:140)
         *   	PluginClassLoader for durable-task//org.jenkinsci.plugins.durabletask.FileMonitoringTask.launch(FileMonitoringTask.java:132)
         *   	PluginClassLoader for workflow-durable-task-step//org.jenkinsci.plugins.workflow.steps.durable_task.DurableTaskStep$Execution.start(DurableTaskStep.java:330)
         *   	PluginClassLoader for workflow-cps//org.jenkinsci.plugins.workflow.cps.DSL.invokeStep(DSL.java:339)
         *   	PluginClassLoader for workflow-cps//org.jenkinsci.plugins.workflow.cps.DSL.invokeMethod(DSL.java:199)
         *   	org.codehaus.groovy.runtime.callsite.PogoMetaClassSite.call(PogoMetaClassSite.java:47)
         *   	org.codehaus.groovy.runtime.callsite.CallSiteArray.defaultCall(CallSiteArray.java:47)
         *   	org.codehaus.groovy.runtime.callsite.AbstractCallSite.call(AbstractCallSite.java:116)
         *   	PluginClassLoader for workflow-cps//com.cloudbees.groovy.cps.sandbox.DefaultInvoker.methodCall(DefaultInvoker.java:20)
         *   	PluginClassLoader for workflow-cps//org.jenkinsci.plugins.workflow.cps.LoggingInvoker.methodCall(LoggingInvoker.java:124)
         *   	sh.ciWrapSh(sh.groovy:49)
         *   	sh.call(sh.groovy:93)
         *   	buildMatrixCellCI.call(buildMatrixCellCI.groovy:468)
         *   	___cps.transform___(Native Method)
         *   ...
         *
         * Other observed Durable Task launch paths have the same remoting
         * wait, then FilePath.write or FileMonitoringTask.getAgentInfo
         * -> BourneShellScript.launchWithCookie -> FileMonitoringTask.launch
         * -> DurableTaskStep$Execution.start.
         */
        if (!(t instanceof InterruptedException)) return false

        int requestCall = -1
        int channelCall = -1
        int filePathAct = -1
        int filePathMkdirs = -1
        int setupControlDir = -1
        int filePathWrite = -1
        int getAgentInfo = -1
        int launchWithCookie = -1
        int fileMonitoringLaunch = -1
        int durableTaskStart = -1
        StackTraceElement[] frames = t.getStackTrace()
        for (int i = 0; i < frames.length; i++) {
            StackTraceElement frame = frames[i]
            if (requestCall < 0 && frame.getClassName() == 'hudson.remoting.Request' && frame.getMethodName() == 'call')
                requestCall = i
            if (channelCall < 0 && frame.getClassName() == 'hudson.remoting.Channel' && frame.getMethodName() == 'call')
                channelCall = i
            if (filePathAct < 0 && frame.getClassName() == 'hudson.FilePath' && frame.getMethodName() == 'act')
                filePathAct = i
            if (filePathMkdirs < 0 && frame.getClassName() == 'hudson.FilePath' && frame.getMethodName() == 'mkdirs')
                filePathMkdirs = i
            if (setupControlDir < 0
                && frame.getClassName() == 'org.jenkinsci.plugins.durabletask.FileMonitoringTask$FileMonitoringController'
                && frame.getMethodName() == 'setupControlDir')
                setupControlDir = i
            if (filePathWrite < 0 && frame.getClassName() == 'hudson.FilePath' && frame.getMethodName() == 'write')
                filePathWrite = i
            if (getAgentInfo < 0
                && frame.getClassName() == 'org.jenkinsci.plugins.durabletask.FileMonitoringTask'
                && frame.getMethodName() == 'getAgentInfo')
                getAgentInfo = i
            if (launchWithCookie < 0
                && frame.getClassName() == 'org.jenkinsci.plugins.durabletask.BourneShellScript'
                && frame.getMethodName() == 'launchWithCookie')
                launchWithCookie = i
            if (fileMonitoringLaunch < 0
                && frame.getClassName() == 'org.jenkinsci.plugins.durabletask.FileMonitoringTask'
                && frame.getMethodName() == 'launch')
                fileMonitoringLaunch = i
            if (durableTaskStart < 0
                && frame.getClassName() == 'org.jenkinsci.plugins.workflow.steps.durable_task.DurableTaskStep$Execution'
                && frame.getMethodName() == 'start')
                durableTaskStart = i
        }

        boolean remotingFilePathCall = (requestCall >= 0
            && channelCall > requestCall
            && filePathAct > channelCall)
        boolean controlDirectorySetup = (remotingFilePathCall
            && filePathMkdirs > filePathAct
            && setupControlDir > filePathMkdirs
            && durableTaskStart > setupControlDir)
        boolean launchScriptWrite = (remotingFilePathCall
            && filePathWrite > filePathAct
            && launchWithCookie > filePathWrite
            && fileMonitoringLaunch > launchWithCookie
            && durableTaskStart > fileMonitoringLaunch)
        boolean agentInfoLookup = (remotingFilePathCall
            && getAgentInfo > filePathAct
            && launchWithCookie > getAgentInfo
            && fileMonitoringLaunch > launchWithCookie
            && durableTaskStart > fileMonitoringLaunch)
        return controlDirectorySetup || launchScriptWrite || agentInfoLookup
    }

    /**
     * Analyze text associated with the {@link Throwable} object (its message,
     * possibly stack trace) to decide if it is likely a networking or agent
     * failure that can be retried by Dynamatrix.groovy (based on its try/catch
     * blocks).
     * @return {@code true} if the exception seems retryable
     * @see #retryableExceptionVerdict
     */
    @NonCPS
    public static boolean isRetryableException(Throwable t) {
        if (t == null) return false
        if (isRemotingInterruptionDuringDurableTaskSetup(t)) return true
        String ts = t.toString()
        // Match logic in Dynamatrix.groovy (approximate for CPS/non-CPS safety)
        if (ts ==~ /.*(Unexpected termination of the channel|Timeout waiting for agent to come back|The channel is closing down or has closed down|Agent was removed|Node is being removed|was marked offline|Connection was broken|Cannot contact .*: java.lang.InterruptedException|java.nio.channels.ClosedChannelException|ChannelClosedException|hudson.remoting.ProxyException|hudson.remoting.RequestAbortedException|hudson.remoting.Channel.close|hudson.slaves.SlaveComputer.closeChannel|hudson.remoting.Channel.terminate|hudson.remoting.Request.abort).*/)
            return true
        if (ts ==~ /.*(Unable to create live FilePath for|No space left on device|Stale NFS file handle|DirectoryIteratorException|FileSystemException).*/)
            return true
        // Should have caught these above by full names
        if (ts ==~ /.*(ClosedChannelException|ProxyException|RequestAbortedException|Channel.close|SlaveComputer.closeChannel|Channel.terminate|Request.abort).*/)
            return true
        if (ts ==~ /.*(java.io.IOException: SSH channel is closed|Error (fetching|cloning) remote repo|Could not resolve host).*/)
            return true
        if (ts ==~ /.*Unable to retrieve node for workspace.*/)
            return true
        // build cell classifier messages
        if (ts ==~ /.*(agent connection|workspace|memory) problem.*/)
            return true
        // legacy fallback
        if (ts ==~ /.*(missing workspace|object directory .* does not exist|check .git\/objects\/info\/alternates|(spawn|fork|exec).*Resource temporarily unavailable).*/)
            return true
        // hudson.remoting.RequestAbortedException, RemotingSystemException, etc.
        if (ts.contains("hudson.remoting.RequestAbortedException") ||
            ts.contains("hudson.remoting.RemotingSystemException") ||
            ts.contains("hudson.remoting.ChannelClosedException"))
            return true
        return false
    }

    /**
     * Shortcut for {@link #isRetryableException}.
     * @return either a {@code null} {@link String},
     *         or {@code "AGENT_DISCONNECTED"}.
     */
    @NonCPS
    public static String retryableExceptionVerdict(Throwable t) {
        return isRetryableException(t) ? 'AGENT_DISCONNECTED' : null
    }

    /**
     * Classify a build-log line that should make a failed matrix cell retryable.
     * @return the existing buildMatrixCell failure category, or {@code null}
     */
    @NonCPS
    public static String buildLogFailureCategory(String contentLine) {
        if (contentLine == null) return null
        switch (contentLine) {
            case ~/.*(missing workspace|object directory .* does not exist|check .git\/objects\/info\/alternates).*/:
            case ~/.*Error (fetching|cloning) remote repo.*/:
            case ~/.*Host key verification failed.*/:   // New build agent, controller or intermediate host needs updated known_hosts
            case ~/.*Permission denied.*/:  // New build agent, controller or intermediate host's public key needs to be known by that agent's authorized_keys
                return 'workspace problem'

            case ~/.*(spawn|fork|exec).*Resource temporarily unavailable.*/:
            case ~/.*No space left on device.*/:
                return 'memory problem'

            // These probably do not appear in shell logs, but just in case:
            case ~/.*(AgentOfflineException|Unable to create live FilePath for|was marked offline|Connection was broken|ChannelClosedException|ClosedChannelException|The channel is closing down or has closed down|Agent was removed|Node is being removed|hudson.remoting.ProxyException|hudson.remoting.RequestAbortedException|hudson.remoting.Channel.close|hudson.slaves.SlaveComputer.closeChannel|hudson.remoting.Channel.terminate|hudson.remoting.Request.abort).*/:
                return 'agent life cycle problem'

            // Make substitutions of progs/files ended up as empty strings?
            case ~/.*bin\/\S+: cannot open : No such file or directory.*/:
                return 'scripting problem'
        }
        return null
    }

    @NonCPS
    public static String castString(def obj) {
        return "<${obj?.getClass()}>(${obj?.toString()})"
    }

    /**
     * Strangely, the Set or list classes I needed in dynamatrix did not include
     * a cartesian multiplication seen in many examples and complained about a
     * <pre>
     *    groovy.lang.MissingMethodException: No signature of method:
     *      java.util.ArrayList.multiply() is applicable for argument
     *      types: (java.util.ArrayList) values: ...
     * </pre>
     * Injecting this method into Collection base class is suggested by the
     * articles linked below (using "Iterable.metaClass.mixin newClassName" or
     * "java.util.Collection.metaClass.newFuncName", but I am not sure how to
     * do that via Jenkins shared library once and for all its use-cases.
     * So the next best thing is to call a function to do stuff.<br/>
     *
     * Inspired by https://rosettacode.org/wiki/Cartesian_product_of_two_or_more_lists#Groovy
     * and https://coviello.blog/2013/05/19/adding-a-method-for-computing-cartesian-product-to-groovys-collections/
     *
     * @see #cartesianSquared
     */
    @NonCPS
    static Iterable cartesianProduct(Iterable a, Iterable b) {
        if (a.size() == 0) return b
        if (b.size() == 0) return a
        assert [a,b].every { it != null }
        def (m,n) = [a.size(),b.size()]
        return ( (0..<(m*n)).inject([]) { List prod, Integer i -> prod << [a[i.intdiv(n)], b[i%n]].flatten().sort() } )
    }

    /**
     * Return a cartesian product of items stored in a single set.
     * This likely can be made more efficient, but this codepath
     * is not too hot in practice anyway.
     *
     * @see #cartesianProduct
     */
    static Iterable cartesianSquared(Iterable arr) {
        Iterable res = []
        arr.each() {def a ->
            // Be more forgiving of parameters that are just arrays of strings, etc.
            if (!(a instanceof java.lang.Iterable)) a = [a]
            if (res.size() == 0) {
                if (arr.size() == 1) {
                    // For a single-element source Set, we still want
                    // to return a Set of Sets to be consistent
                    //res = [a]
                    res = cartesianProduct(a, [])
                } else {
                    // Proceed to multiply below with next arr elements
                    res = a
                }
            } else {
                res = cartesianProduct(res, a)
            }
        }
        return res
    }

    /**
     * For objects that are like an Array, List or Set, this routine
     * simply appends contents of "addon" to "orig".<br/>
     *
     * For Maps it recurses, so it can process the object which is value
     * in a Map for same key.<br/>
     *
     * For other types, replace orig with addon.<br/>
     *
     * Returns the result of merge (or whatever did happen there).
     */
    static def mergeMapSet(def orig, def addon, boolean debug = false) {
        // Note: debug println() below might not go anywhere
        if (isList(orig)) {
            if (isList(addon)) {
                // Concatenate
                if (debug) println "Both orig and addon are arrays, concatenate:\n  ${orig}\n+ ${addon}\n"
                return (orig + addon)
            }
            // For other types, append as a single new array item
            if (debug) println "The orig is an array, addon is not; append it:\n  ${orig}\n+ ${addon}\n"
            return (orig << addon)
        }

        if (isMap(orig)) {
            if (isMap(addon)) {
                if (debug) println "Both orig and addon are Maps, concatenate recursively:\n  ${orig}\n+ ${addon}\n"
                addon.keySet().each() {def k ->
                    if (orig.containsKey(k)) {
                        if (debug) println "+ Merging orig[${k}]=${orig[k]} with addon[${k}]=${addon[k]}"
                        orig[k] = mergeMapSet(orig[k], addon[k])
                    } else {
                        if (debug) println "+ Adding new orig[${k}] from addon[${k}]=${addon[k]}\n"
                        orig[k] = addon[k]
                    }
                }
                return orig
            }
            throw new Exception("Can not mergeMapSet() a non-Map: ${castString(addon)} into a Map: ${castString(orig)}")
        }

        // For other types, replace with new value
        if (debug) println "Both orig and addon are neither arrays nor maps, replace:\n${orig}\n${addon}\n"
        return addon
    } // mergeMapSet()

    /** Helper for {@link Dynamatrix} class */
    @NonCPS
    static String prepare_MATRIX_TAG(String matrixTag, String stageName) {
        String MATRIX_TAG = matrixTag
        if (MATRIX_TAG == null) {
            MATRIX_TAG = stageName.trim()
            if ("MATRIX_TAG=" in MATRIX_TAG) {
                MATRIX_TAG = MATRIX_TAG - ~/^MATRIX_TAG="*/ - ~/"*$/
            }
        }
        return MATRIX_TAG
    }

    /**
     * Convert a {@link String} into a {@link hudson.model.Result} with added
     * consideration for values defined by the dynamatrix ecosystem.
     * May return {@code null} for states which do not map into
     * a Jenkins standard Result value.
     * @param k A String key, with either one of Jenkins standard
     *  {@link hudson.model.Result} values, or a dynamatrix state machine
     *  and/or enhanced-debugging value:
     *  ['STARTED', 'RESTARTED', 'COMPLETED', 'AGENT_DISCONNECTED', 'AGENT_TIMEOUT'] as {@code null},
     *  ['ABORTED_SAFE'] as {@link Result#ABORTED},
     *  ['DEBUG-EXC-(FAILURE|UNKNOWN):.*', '.*Exception', 'UNKNOWN', 'Throwable'] as {@link Result#FAILURE}.
     * @return  A {@link hudson.model.Result} constant, or {@code null}.
     *
     * @see Dynamatrix#getWorstResult
     * @see Dynamatrix#setWorstResult(String)
     * @see Dynamatrix#setWorstResult(String, String)
     */
    @NonCPS
    static Result resultFromString(String k) {
        Result r = null
        try {
            // To maintain, search this code base for strings passed via:
            //   dsbcResultInterim =
            //   countStagesIncrement
            //   setWorstResult
            switch (k) {
                case ['STARTED', 'RESTARTED', 'COMPLETED', 'AGENT_DISCONNECTED', 'AGENT_TIMEOUT']: break;
                case 'ABORTED_SAFE':
                    r = Result.fromString('ABORTED')
                    break
                case ['UNKNOWN', 'Throwable']:
                    r = Result.FAILURE
                    break
                case ~/^DEBUG-EXC-(FAILURE|UNKNOWN):.*/:
                    r = Result.FAILURE
                    break
                case ~/.*Exception$/:
                    r = Result.FAILURE
                    break
                default:
                    // Note: It seems that any values not recognized by the Result
                    //  class are implicitly cast into a FAILURE!
                    r = Result.fromString(k)
                    break
            }
        } catch (Throwable ignored) {
            r = null
        }
        return r
    }

    /** Helper to treat {@code null} {@link Integer} values as zeroes for counting */
    @NonCPS
    public static Integer intNullZero(Integer i) {
        if (i == null) { return 0 } else { return i }
    }

    /**
     * Parse a version string (like "19", "19.1", "4.4.4", "gcc-4.4.4-illumos")
     * into a list of integers for semver comparison.
     * Assume missing numeric components are zeroes (e.g. "19" = 19.0.0, "19.1" = 19.1.0).
     * Suffixes like "gcc-4.4.4-illumos" are ignored (in practice they do not
     * collide with other installed compilers => treated for now as "4.4.4").
     */
    @NonCPS
    public static List<Integer> parseSemVer(String ver) {
        if (!isStringNotEmpty(ver)) return [0, 0, 0]
        // Suffixes and prefixes like "gcc-4.4.4-illumos" are ignored with a comment
        // that they do not in practice collide with other installed compilers =>
        // treated for now as "4.4.4" (or "gcc version 4.4.4").
        def matcher = ver =~ /(\d+(?:\.\d+)*)/
        if (matcher.find()) {
            String verNum = matcher.group(1)
            List<Integer> parts = verNum.split('\\.').collect { it.isInteger() ? it.toInteger() : 0 }
            while (parts.size() < 3) {
                parts.add(0)
            }
            return parts
        }
        return [0, 0, 0]
    }

    /**
     * Compare two semantic versions according to semver rules.
     * Missing numeric components are zeroes, e.g. "19" (19.0.0) < "19.1" (19.1.0).
     */
    @NonCPS
    public static int compareSemVer(String v1, String v2) {
        List<Integer> p1 = parseSemVer(v1)
        List<Integer> p2 = parseSemVer(v2)
        int maxLen = Math.max(p1.size(), p2.size())
        for (int i = 0; i < maxLen; i++) {
            int c1 = i < p1.size() ? p1[i] : 0
            int c2 = i < p2.size() ? p2[i] : 0
            if (c1 != c2) {
                return c1 <=> c2
            }
        }
        return 0
    }

    /**
     * Sort a collection of version strings according to semantic versioning.
     *
     * Marked @NonCPS to avoid CPS serialization of the Comparator used in list.sort().
     * The comparator callback must also be @NonCPS because Jenkins can CPS-transform
     * methods in anonymous inner classes independently, causing a CPS method mismatch
     * when list.sort() invokes compare().
     */
    @NonCPS
    public static List<String> sortSemVer(Collection versions, boolean ascending = true) {
        if (versions == null) return []
        List<String> list = new ArrayList<String>(versions.collect { it?.toString() }.findAll { isStringNotEmpty(it) })
        final boolean asc = ascending
        java.util.Comparator<String> comparator = new java.util.Comparator<String>() {
            @NonCPS
            @Override
            public int compare(String a, String b) {
                int cmp = compareSemVer(a, b)
                return asc ? cmp : -cmp
            }
        }
        list.sort(comparator)
        return list
    }

    /**
     * Generally resolve MIN, MAX, NOT_MIN, !MIN, NOT_MAX, !MAX, EXTREME, EXTREMES,
     * MIN_MAX, !EXTREME, !EXTREMES, !MIN_MAX, NOT_EXTREME, NOT_EXTREMES,
     * or NOT_MIN_MAX semantic versions for a compiler or interpreter key,
     * taking into account constraints and exclusion combos defined in
     * {@link DynamatrixSingleBuildConfig} e.g. for C or CXX standard versions.<br/>
     *
     * There are additional methods for more specific support of such syntax,
     * e.g. to compare those C/CXX standard versions according to compiler
     * chosen in a dynamatrix cell.<br/>
     *
     * NOTE: If an agent only has one version installed, that single version
     * is simultaneously MIN and MAX, and is *not* tagged as NOT_MAX, NOT_MIN,
     * NOT_EXTREME, etc.
     *
     * @return A list of matching versions (empty list if none match).
     *
     * @see UtilsCStd#resolveExtremeCStdVersions
     * @see UtilsCStd#resolveExtremeCStdPairs
     */
    public static List<String> resolveExtremeVersions(
        String compilerKey,
        String mode,
        Collection candidateVersions,
        Collection standardConstraints = [],
        Collection excludeCombos = []
    ) {
        if (!isListNotEmpty(candidateVersions)) return []
        List<String> versions = candidateVersions.collect { it?.toString()?.trim() }.findAll { isStringNotEmpty(it) }
        if (versions.isEmpty()) return []

        List<String> validVersions = []
        if (isListNotEmpty(standardConstraints) && isListNotEmpty(excludeCombos)) {
            // Only consider concrete standard constraints (e.g. CSTDVERSION=11, CSTDVERSION_c=99),
            // ignoring extreme placeholders like MAX, MIN, NOT_MAX, etc.
            Collection concreteConstraints = standardConstraints.findAll {
                !(it?.toString() =~ /^CSTDVERSION(_[A-Za-z0-9]+)?=(MAX|MIN|NOT_MAX|!MAX|NOT_MIN|!MIN|EXTREME|EXTREMES|MIN_MAX|!EXTREME|!EXTREMES|!MIN_MAX|NOT_EXTREME|NOT_EXTREMES|NOT_MIN_MAX)$/)
            }
            if (isListNotEmpty(concreteConstraints)) {
                versions.each { String ver ->
                    boolean isExcluded = false
                    // Check if this compiler/interpreter version with standard
                    // constraints hits any excludeCombos currently defined in
                    // the DynamatrixSingleBuildConfig class:
                    DynamatrixSingleBuildConfig testDsbc = new DynamatrixSingleBuildConfig(null)
                    testDsbc.buildLabelSet = ["${compilerKey}=${ver}"] as Set
                    testDsbc.virtualLabelSet = (concreteConstraints as Set)
                    if (testDsbc.matchesConstraints(excludeCombos as Set)) {
                        isExcluded = true
                    }
                    if (!isExcluded) {
                        validVersions << ver
                    }
                }
            } else {
                validVersions = new ArrayList<>(versions)
            }
        }

        List<String> targetList = (isListNotEmpty(standardConstraints) && isListNotEmpty(excludeCombos)) ? validVersions : versions
        List<String> sorted = sortSemVer(targetList, true)
        if (sorted.isEmpty()) return []

        String m = mode ? mode.trim() : "MAX"
        if (sorted.size() <= 1) {
            // Single-version case: the only version is simultaneously MIN and MAX.
            // It must not be tagged as NOT_MAX, NOT_MIN, or NOT_EXTREME.
            if (m in ['MIN', 'MAX', 'EXTREME', 'EXTREMES', 'MIN_MAX']) {
                return sorted
            } else {
                // NOT_MIN / !MIN / NOT_MAX / !MAX / !EXTREME / NOT_EXTREME / etc.
                return []
            }
        }

        if (m == 'MIN') {
            return [sorted[0]]
        } else if (m == 'MAX') {
            return [sorted[sorted.size() - 1]]
        } else if (m in ['NOT_MIN', '!MIN']) {
            return sorted.subList(1, sorted.size())
        } else if (m in ['NOT_MAX', '!MAX']) {
            return sorted.subList(0, sorted.size() - 1)
        } else if (m in ['EXTREME', 'EXTREMES', 'MIN_MAX']) {
            return [sorted[0], sorted[sorted.size() - 1]].unique()
        } else if (m in ['!EXTREME', '!EXTREMES', '!MIN_MAX', 'NOT_EXTREME', 'NOT_EXTREMES', 'NOT_MIN_MAX']) {
            if (sorted.size() >= 3) {
                return sorted.subList(1, sorted.size() - 1)
            } else {
                return []
            }
        } else {
            return []
        }
    }

    /**
     * Resolve extreme semantic version for a compiler or interpreter key,
     * taking into account C or CXX standard version constraints and exclusion combos.
     */
    public static String resolveExtremeVersion(
        String compilerKey,
        String mode,
        Collection candidateVersions,
        Collection standardConstraints = [],
        Collection excludeCombos = []
    ) {
        List<String> vers = resolveExtremeVersions(compilerKey, mode, candidateVersions, standardConstraints, excludeCombos)
        if (vers.isEmpty()) return null
        return vers[0]
    }

    /** Take {@code blcSet[]} which is a Set of Sets (equivalent to field
     * {@link Dynamatrix#buildLabelCombosFlat} in the class), with contents like this:
     * <pre>
     * [ [ARCH_BITS=64 ARCH64=amd64, COMPILER=CLANG CLANGVER=9, OS_DISTRO=openindiana],
     *   [ARCH_BITS=32 ARCH32=armv7l, COMPILER=GCC GCCVER=4.9, OS_DISTRO=debian] ]
     * </pre>
     * ...and convert into a Map where keys are agent label expression strings.
     */
    // WARNING: NOT @NonCPS here, some code treats args as ArrayList and CPS helps it find this implementation
    static Map<String, Set> mapBuildLabelExpressions(Collection blcSet) {
        /** Equivalent to buildLabelsAgents in the class */
        Map<String, Set> blaMap = [:]
        if (blcSet != null) {
            blcSet.each() { def combo ->
                if (combo == null) return
                Collection comboColl = (combo instanceof Collection) ? combo : [combo]
                // Note that labels can be composite, e.g. "COMPILER=GCC GCCVER=1.2.3"
                // ble == build label expression
                String ble = String.join('&&', comboColl).replaceAll('\\s+', '&&')
                blaMap[ble] = comboColl as Set
            }
        }
        return blaMap
    }

    /**
     * Safe wrapper for sorting collections in CPS-transformed code.<br/>
     *
     * PROBLEM: When .sort() is called without an explicit Comparator in CPS-transformed
     * code, Java's ArrayList.sort() uses internal closures. The CPS plugin tries to
     * serialize these implicit closures but fails with type mismatches:
     * <pre>
     *   "expected to call java.util.ArrayList.sort but wound up catching CpsClosure2.call"
     * </pre>
     *
     * This is similar to the removeIf() issue where Java default methods with
     * closures cause CPS serialization conflicts (see Dynamatrix.groovy).<br/>
     *
     * SOLUTION: This method is marked @NonCPS, so sorting happens outside CPS
     * transformation context, allowing Groovy's native .sort() to work safely.
     * The method is safe to be @NonCPS because it only performs collection sorting
     * with no pipeline steps, side effects, or impure logic.<br/>
     *
     * IMPORTANT: Returns a new ArrayList to match Groovy's native .sort() behavior
     * on Sets (which also returns a new ArrayList). This is critical because
     * Jenkins pipeline steps like withEnv() expect List<String> for their
     * parameters, not Set implementations like LinkedHashSet.<br/>
     *
     * @param collection The collection to sort
     * @return A new ArrayList containing the sorted elements
     */
    @NonCPS
    static Collection sortSafeForCPS(Collection collection) {
        if (collection == null) return collection
        return new ArrayList(collection.sort())
    }
}
