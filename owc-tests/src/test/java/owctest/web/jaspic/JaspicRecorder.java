package owctest.web.jaspic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** JASPIC 对齐测试用的调用记录器（测试 JVM 与 webapp 共享同一 test-classes 类加载）。 */
public final class JaspicRecorder {

    private JaspicRecorder() {
    }

    public static final class Validation {
        public final String uri;
        public final String query;
        public final boolean mapMandatory;
        public final boolean policyMandatory;
        public final boolean isAuthenticationRequest;
        public final boolean hasAuthTypeKey;
        public final boolean isMandatoryKeyPresent;
        public final String principalBefore;
        public final boolean customPrincipalBefore;

        Validation(String uri, String query, boolean mapMandatory, boolean policyMandatory,
                   boolean isAuthenticationRequest, boolean hasAuthTypeKey, boolean isMandatoryKeyPresent,
                   String principalBefore, boolean customPrincipalBefore) {
            this.uri = uri;
            this.query = query;
            this.mapMandatory = mapMandatory;
            this.policyMandatory = policyMandatory;
            this.isAuthenticationRequest = isAuthenticationRequest;
            this.hasAuthTypeKey = hasAuthTypeKey;
            this.isMandatoryKeyPresent = isMandatoryKeyPresent;
            this.principalBefore = principalBefore;
            this.customPrincipalBefore = customPrincipalBefore;
        }

        @Override
        public String toString() {
            return "Validation[uri=" + uri + ", query=" + query + ", mapMandatory=" + mapMandatory
                    + ", policyMandatory=" + policyMandatory + ", isAuthRequest=" + isAuthenticationRequest
                    + ", principalBefore=" + principalBefore + ", customBefore=" + customPrincipalBefore + "]";
        }
    }

    private static final List<String> EVENTS = Collections.synchronizedList(new ArrayList<>());
    private static final List<Validation> VALIDATIONS = Collections.synchronizedList(new ArrayList<>());
    private static final List<Boolean> INIT_POLICIES = Collections.synchronizedList(new ArrayList<>());

    public static void reset() {
        EVENTS.clear();
        VALIDATIONS.clear();
        INIT_POLICIES.clear();
    }

    static void event(String event) {
        EVENTS.add(event);
    }

    static void recordInit(boolean mandatory) {
        INIT_POLICIES.add(mandatory);
    }

    static void recordValidation(String uri, String query, boolean mapMandatory, boolean policyMandatory,
                                 boolean isAuthenticationRequest, boolean hasAuthTypeKey,
                                 boolean isMandatoryKeyPresent, String principalBefore,
                                 boolean customPrincipalBefore) {
        VALIDATIONS.add(new Validation(uri, query, mapMandatory, policyMandatory, isAuthenticationRequest,
                hasAuthTypeKey, isMandatoryKeyPresent, principalBefore, customPrincipalBefore));
    }

    public static List<String> events() {
        synchronized (EVENTS) {
            return new ArrayList<>(EVENTS);
        }
    }

    public static List<Validation> validations() {
        synchronized (VALIDATIONS) {
            return new ArrayList<>(VALIDATIONS);
        }
    }

    public static List<Boolean> initPolicies() {
        synchronized (INIT_POLICIES) {
            return new ArrayList<>(INIT_POLICIES);
        }
    }
}
