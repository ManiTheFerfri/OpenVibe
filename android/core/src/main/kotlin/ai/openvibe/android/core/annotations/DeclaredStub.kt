// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.annotations

/**
 * Marks a compile-time stub interface/implementation that must be replaced by [targetMilestone].
 * CI gate `CI-STUB-01` blocks release builds if any `@DeclaredStub` remains.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class DeclaredStub(val targetMilestone: String)
