package com.fintech.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.gateway")
public class GatewayProperties {

    /**
     * Strip leading "/api/v1" before matching security rules, rate limits, and downstream routes.
     * Bridges the V2.3 "/api/v1" public contract to the unprefixed downstream Spring services.
     */
    private boolean stripApiV1Prefix = true;

    /**
     * Trust X-Forwarded-For when resolving client IP for rate limiting.
     * Keep false for direct exposure; set true only behind a trusted Ingress / reverse proxy.
     */
    private boolean trustProxyHeaders = false;

    private RateLimit rateLimit = new RateLimit();

    public boolean isStripApiV1Prefix() {
        return stripApiV1Prefix;
    }

    public void setStripApiV1Prefix(boolean stripApiV1Prefix) {
        this.stripApiV1Prefix = stripApiV1Prefix;
    }

    public boolean isTrustProxyHeaders() {
        return trustProxyHeaders;
    }

    public void setTrustProxyHeaders(boolean trustProxyHeaders) {
        this.trustProxyHeaders = trustProxyHeaders;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public void setRateLimit(RateLimit rateLimit) {
        this.rateLimit = rateLimit;
    }

    public static class RateLimit {
        private boolean enabled = true;
        private int maxBuckets = 10_000;
        private long loginPerMinute = 5;
        private long registerPerHour = 3;
        private long forgotPasswordPerHour = 3;
        private long lookupPerMinute = 10;
        private long paymentRequestsPerMinute = 5;
        private long defaultPerMinute = 200;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxBuckets() {
            return maxBuckets;
        }

        public void setMaxBuckets(int maxBuckets) {
            this.maxBuckets = maxBuckets;
        }

        public long getLoginPerMinute() {
            return loginPerMinute;
        }

        public void setLoginPerMinute(long loginPerMinute) {
            this.loginPerMinute = loginPerMinute;
        }

        public long getRegisterPerHour() {
            return registerPerHour;
        }

        public void setRegisterPerHour(long registerPerHour) {
            this.registerPerHour = registerPerHour;
        }

        public long getForgotPasswordPerHour() {
            return forgotPasswordPerHour;
        }

        public void setForgotPasswordPerHour(long forgotPasswordPerHour) {
            this.forgotPasswordPerHour = forgotPasswordPerHour;
        }

        public long getLookupPerMinute() {
            return lookupPerMinute;
        }

        public void setLookupPerMinute(long lookupPerMinute) {
            this.lookupPerMinute = lookupPerMinute;
        }

        public long getPaymentRequestsPerMinute() {
            return paymentRequestsPerMinute;
        }

        public void setPaymentRequestsPerMinute(long paymentRequestsPerMinute) {
            this.paymentRequestsPerMinute = paymentRequestsPerMinute;
        }

        public long getDefaultPerMinute() {
            return defaultPerMinute;
        }

        public void setDefaultPerMinute(long defaultPerMinute) {
            this.defaultPerMinute = defaultPerMinute;
        }
    }
}
