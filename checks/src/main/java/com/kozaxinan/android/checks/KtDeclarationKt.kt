package com.kozaxinan.android.checks

import com.android.tools.lint.client.api.JavaEvaluator
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.impl.source.PsiClassReferenceType
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDeclarationWithReturnType
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UEnumConstant
import org.jetbrains.uast.UField
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.getContainingUClass
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.toUElementOfType

internal fun KtDeclaration.kotlinTypeSimpleName(): String? {
    val typedDeclaration = this as? KtDeclarationWithReturnType ?: return null
    return try {
        analyze(typedDeclaration) {
            (typedDeclaration.returnType as? KaClassType)?.classId?.shortClassName?.asString()
        }
    } catch (_: Exception) {
        null
    }
}


fun UField.isTypeMutable(evaluator: JavaEvaluator): Boolean {
    // Trivial check for Kotlin mutable collections. See its doc for details.
    // Note this doesn't work on typealiases, which unfortunately we can't really
    // do anything about
    if (
        (sourcePsi as? KtParameter)?.text.matchesAnyOf(KnownMutableKotlinCollections)
    ) {
        return true
    }

    val kotlinSimpleName = (sourcePsi as? KtDeclaration)?.kotlinTypeSimpleName()
    if (kotlinSimpleName == "MutableCollection" || kotlinSimpleName in KnownMutableCommonTypesSimpleNames) {
        return true
    }

    val uParamClass = type.let(evaluator::getTypeClass)?.toUElementOfType<UClass>() ?: return false

    return uParamClass.javaPsi.name in KnownMutableCommonTypesSimpleNames
}

/** Lint can't read "Mutable*" Kotlin collections that are compiler intrinsics. */
val KnownMutableKotlinCollections =
    sequenceOf(
        ".*MutableMap(\\s)?<.*,(\\s)?.*>\\??",
        ".*MutableSet(\\s)?<.*>\\??",
        ".*MutableList(\\s)?<.*>\\??",
        ".*MutableCollection(\\s)?<.*>\\??",
    )
        .map(::Regex)

val KnownMutableCommonTypesSimpleNames =
    setOf(
        // Set
        "MutableSet",
        "ArraySet",
        "HashSet",
        // List
        "MutableList",
        "ArrayList",
        // Array
        "SparseArray",
        "SparseArrayCompat",
        "LongSparseArray",
        "SparseBooleanArray",
        "SparseIntArray",
        // Map
        "MutableMap",
        "HashMap",
        "Hashtable",
        // Compose
        "MutableState",
        // Flow
        "MutableStateFlow",
        "MutableSharedFlow",
        // RxJava & RxRelay
        "PublishSubject",
        "BehaviorSubject",
        "ReplaySubject",
        "PublishRelay",
        "BehaviorRelay",
        "ReplayRelay",
    )

fun String?.matchesAnyOf(patterns: Sequence<Regex>): Boolean {
    if (isNullOrEmpty()) return false
    for (regex in patterns) {
        if (matches(regex)) return true
    }
    return false
}

fun hasThrowableSuperClass(uClass: UClass?): Boolean {
    var superClass: PsiClass? = uClass?.javaPsi
    while (superClass != null) {
        if (superClass.qualifiedName == "java.lang.Throwable" || superClass.qualifiedName == "kotlin.Throwable") {
            return true
        }
        superClass = superClass.superClass
    }
    return false
}

fun hasStringSuperClass(uClass: UClass?): Boolean {
    var superClass: PsiClass? = uClass?.javaPsi
    while (superClass != null) {
        if (superClass.qualifiedName == "java.lang.String" || superClass.qualifiedName == "kotlin.String") {
            return true
        }
        superClass = superClass.superClass
    }
    return false
}

fun findAllInnerFields(
    typeRef: PsiClassType,
    visitedTypes: MutableSet<PsiClassType> = mutableSetOf(),
): Set<UField> {
    val actualReturnType = findGenericClassType(typeRef)
    if (PsiPrimitiveType.getUnboxedType(actualReturnType) != null) {
        return emptySet()
    }
    val typeClass: UClass = actualReturnType
        .resolve()
        .toUElement() as? UClass
        ?: return emptySet()

    if (visitedTypes.contains(actualReturnType)) {
        return setOf()
    }
    visitedTypes.add(actualReturnType)

    val innerFields: Set<UField> = typeClass
        .fields
        .filterNot(UField::hasSuperClassWithNonFinalValue)
        .filterNot { it.isStatic && it !is UEnumConstant }
        .toSet()

    return innerFields +
            innerFields
                .asSequence()
                .filterNot { it.isStatic }
                .map { it.type }
                .filterIsInstance<PsiClassType>()
                .filterNot { visitedTypes.contains(it) }
                .map { innerTypeRef -> findAllInnerFields(innerTypeRef, visitedTypes) }
                .flatten()
                .toSet()
}

fun UField.hasSuperClassWithNonFinalValue(): Boolean =
    hasThrowableSuperClass(getContainingUClass()) || hasStringSuperClass(getContainingUClass())

fun findGenericClassType(returnType: PsiClassType): PsiClassType {
    val substitutor: PsiSubstitutor = returnType
        .resolveGenerics()
        .substitutor
    return if (substitutor == PsiSubstitutor.EMPTY) {
        returnType
    } else {
        when (val psiType: PsiType? = substitutor.substitutionMap.values.first()) {
            is PsiClassReferenceType -> findGenericClassType(psiType)
            is PsiWildcardType -> {
                when {
                    psiType.isSuper -> {
                        findGenericClassType(psiType.superBound as PsiClassType)
                    }

                    psiType.isExtends -> {
                        findGenericClassType(psiType.extendsBound as PsiClassType)
                    }

                    else -> {
                        returnType
                    }
                }
            }

            else -> returnType
        }
    }
}

fun UMethod.isSuspend(): Boolean =
    (sourcePsi as? KtModifierListOwner)?.hasModifier(KtTokens.SUSPEND_KEYWORD) == true
