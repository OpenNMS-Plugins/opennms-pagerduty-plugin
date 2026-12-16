/*******************************************************************************
 * This file is part of OpenNMS(R).
 *
 * Copyright (C) 2026-2026 The OpenNMS Group, Inc.
 * OpenNMS(R) is Copyright (C) 1999-2026 The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is a registered trademark of The OpenNMS Group, Inc.
 *
 * OpenNMS(R) is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * OpenNMS(R) is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with OpenNMS(R).  If not, see:
 *      http://www.gnu.org/licenses/
 *
 * For more information contact:
 *     OpenNMS(R) Licensing <license@opennms.org>
 *     http://www.opennms.org/
 *     http://www.opennms.com/
 *******************************************************************************/

package org.opennms.integrations.pagerduty;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

import org.apache.commons.jexl3.JexlArithmetic;
import org.apache.commons.jexl3.JexlBuilder;
import org.apache.commons.jexl3.JexlContext;
import org.apache.commons.jexl3.JexlEngine;
import org.apache.commons.jexl3.JexlException;
import org.apache.commons.jexl3.JexlExpression;
import org.apache.commons.jexl3.JexlInfo;
import org.apache.commons.jexl3.MapContext;
import org.apache.commons.jexl3.introspection.JexlPermissions;
import org.opennms.integration.api.v1.model.Alarm;

/**
 * Compiles and evaluates the JEXL filters. The forwarder and the eval-jexl command share it.
 */
public final class JexlFilterEngine {

    private static final Pattern IPV6_CHARACTERS = Pattern.compile("[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*");

    /**
     * Compares an IP address as "10.0.0.1" and as "/10.0.0.1". The second form is the toString()
     * of an InetAddress, which filters had to use before version 1.1. The operators == and != accept
     * each form of an IPv6 address, such as "fd00::10".
     */
    private static final JexlArithmetic ARITHMETIC = new JexlArithmetic(true) {
        @Override
        public boolean equals(Object left, Object right) {
            return super.equals(left, right)
                    || (left instanceof InetAddress && right instanceof CharSequence && sameAddress((InetAddress) left, right.toString()))
                    || (right instanceof InetAddress && left instanceof CharSequence && sameAddress((InetAddress) right, left.toString()));
        }

        private boolean sameAddress(InetAddress address, String text) {
            if (address.getHostAddress().equals(text)) {
                return true;
            }
            if (!IPV6_CHARACTERS.matcher(text).matches()) {
                return false;
            }
            try {
                // A text with a colon is never a host name, so this does no DNS lookup
                return address.equals(InetAddress.getByName(text));
            } catch (UnknownHostException e) {
                return false;
            }
        }

        // The operators =~ and !~ go through contains(pattern, value)
        @Override
        public Boolean contains(Object container, Object value) {
            Boolean result = super.contains(container, value);
            if (Boolean.TRUE.equals(result) || !(value instanceof InetAddress)) {
                return result;
            }
            return super.contains(container, plain(value));
        }

        private Object plain(Object address) {
            return ((InetAddress) address).getHostAddress();
        }
    };

    /**
     * JEXL 3.3+ restricts introspection by default, which hides every property of the alarm
     * from filter expressions. Allow the OpenNMS Integration API model classes explicitly,
     * including AlarmType which lives in the config.events package.
     */
    private static final JexlEngine JEXL = new JexlBuilder()
            .arithmetic(ARITHMETIC)
            .permissions(JexlPermissions.RESTRICTED.compose(
                    "org.opennms.integration.api.v1.model.*",
                    "org.opennms.integration.api.v1.config.events.*"))
            .create();

    private static final Pattern JAVA_CALLER = Pattern.compile("^\\S+@\\d+:\\d+\\s*");

    private JexlFilterEngine() {
    }

    /**
     * @throws FilterException if the expression is not valid. The message gives the position of the error.
     */
    public static JexlExpression compile(String expression) {
        try {
            return JEXL.createExpression(expression);
        } catch (RuntimeException e) {
            throw new FilterException(describe(e), e);
        }
    }

    /**
     * Evaluates the expression against the given alarm.
     *
     * @throws FilterException if the expression fails or does not evaluate to a boolean
     */
    public static boolean evaluate(JexlExpression expression, Alarm alarm) {
        final JexlContext jc = new MapContext();
        jc.set("alarm", alarm);
        final Object result;
        try {
            result = expression.evaluate(jc);
        } catch (RuntimeException e) {
            // JexlException for most failures, but others such as PatternSyntaxException escape as-is
            throw new FilterException(describe(e), e);
        }
        if (result instanceof Boolean) {
            return (Boolean) result;
        }
        throw new FilterException("Expression did not evaluate to a boolean, got: " + result, null);
    }

    // JEXL starts a message with the Java caller, such as JexlFilterEngine.compile:96@1:22.
    // This keeps the error and the position in the expression.
    private static String describe(RuntimeException e) {
        if (!(e instanceof JexlException) || ((JexlException) e).getInfo() == null) {
            return String.valueOf(e.getMessage());
        }
        JexlInfo info = ((JexlException) e).getInfo();
        String message = String.valueOf(e.getMessage());
        return JAVA_CALLER.matcher(message).replaceFirst("") + " at line " + info.getLine() + ", column " + info.getColumn();
    }

    public static class FilterException extends RuntimeException {
        public FilterException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
