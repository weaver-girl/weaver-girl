/* The native half of weaver-girl's native hook layer.
 *
 * A native method has no bytecode, so the only place to observe it is its address. The JVMTI
 * event JVMTI_EVENT_NATIVE_METHOD_BIND tells us that address the moment the VM binds it; this
 * code puts a libffi closure there instead. The closure calls back into Java
 * (NativeHookRegistry), runs the original implementation, and reports what it returned or threw.
 *
 * This is the layer a bytecode weaver cannot reach (Byte Buddy included) and the one jvm-sandbox
 * reaches only for renamed proxies. It is how a JDK-internal or library native became observable.
 *
 * Build: scripts/build-native.sh (needs a JDK for the JNI headers and libffi).
 */
#include <jni.h>
#include <jvmti.h>
#include <ffi.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#define K_VOID 0
#define K_BOOL 1
#define K_BYTE 2
#define K_CHAR 3
#define K_SHORT 4
#define K_INT 5
#define K_LONG 6
#define K_FLOAT 7
#define K_DOUBLE 8
#define K_REF 9

/* Method IDs the hot path needs, resolved once at load. */
typedef struct {
  jclass registryClass;
  jmethodID enterMid;
  jmethodID exitMid;
  jmethodID versionMid;
  jmethodID bindMid;
  jmethodID isSkipMid;
  jclass objectClass;

  jclass boxClass[9];      /* indexed by K_* */
  jmethodID boxValueOf[9];
  jmethodID unboxValue[9];
} Registry_Ids;

static Registry_Ids g_ids;
static JavaVM *g_vm;
static jvmtiEnv *g_jvmti;
static volatile jboolean g_disabled = JNI_FALSE;

/* ---------------------------------------------------------------------------------------------- */
/* Type mapping                                                                                   */
/* ---------------------------------------------------------------------------------------------- */

static int kindOf(char c) {
  switch (c) {
    case 'Z': return K_BOOL;
    case 'B': return K_BYTE;
    case 'C': return K_CHAR;
    case 'S': return K_SHORT;
    case 'I': return K_INT;
    case 'J': return K_LONG;
    case 'F': return K_FLOAT;
    case 'D': return K_DOUBLE;
    case 'V': return K_VOID;
    default: return K_REF;
  }
}

static ffi_type *ffiTypeOf(int kind) {
  switch (kind) {
    case K_BOOL: return &ffi_type_uint8;
    case K_BYTE: return &ffi_type_sint8;
    case K_CHAR: return &ffi_type_uint16;
    case K_SHORT: return &ffi_type_sint16;
    case K_INT: return &ffi_type_sint32;
    case K_LONG: return &ffi_type_sint64;
    case K_FLOAT: return &ffi_type_float;
    case K_DOUBLE: return &ffi_type_double;
    default: return &ffi_type_pointer;
  }
}

/* Parses "([args])ret" into argument kinds. Returns the argument count; writes the return kind. */
static unsigned parseDescriptor(const char *desc, int *kinds, int maxKinds, int *retKind) {
  const char *p = desc + 1;
  unsigned n = 0;
  while (*p && *p != ')') {
    while (*p == '[') p++;
    int kind = kindOf(*p);
    if (n < maxKinds) kinds[n] = kind;
    n++;
    if (*p == 'L') {
      while (*p && *p != ';') p++;
    }
    p++;
  }
  *retKind = (*p == ')') ? kindOf(p[1]) : K_VOID;
  return n;
}

/* ---------------------------------------------------------------------------------------------- */
/* A hook record                                                                                  */
/* ---------------------------------------------------------------------------------------------- */

typedef struct Hook {
  /* Global refs created lazily on the first dispatch (the bind callback must not call JNI). */
  volatile jstring owner;
  volatile jstring name;
  volatile jstring desc;
  char *ownerChars;   /* the same, for the self-class check and logging */
  char *nameChars;
  char *descChars;
  void *orig;
  ffi_cif cif;            /* the JNI convention the entry point is called with */
  ffi_type **argTypes;
  ffi_type *retType;
  int retKind;
  int argCount;
  int *argKinds;
  ffi_closure *closure;
  void *code;
  /* The rule id for this method, re-resolved whenever the registry's version changes. */
  volatile jlong cachedGen;
  volatile jlong cachedRuleId;
  struct Hook *next;
} Hook;

static Hook *g_hooks = NULL;

/* A method the Java side wants observed. The NativeMethodBind callback consults this table and
   replaces the entry only for a method listed here — never for every bound native. Replacing an
   arbitrary JDK-internal native is not safe: some of them (StackTraceElement.initStackTraceElements
   among others) are invoked by the VM directly, and a dispatcher there runs JNI inside VM-internal
   call paths that do not tolerate it. */
typedef struct Rule {
  char *owner;   /* internal name */
  char *name;
  char *desc;    /* "" means any descriptor */
  struct Rule *next;
} Rule;

static Rule *g_rules = NULL;

/* A simple spinlock is enough: the table changes rarely (registration), and the bind callback is
   not a hot path. The dispatcher never takes this lock (it resolves through Java). */
static volatile int g_rulesLock = 0;

static void lockRules(void) {
  while (__atomic_test_and_set(&g_rulesLock, __ATOMIC_ACQUIRE)) {
    /* spin */
  }
}

static void unlockRules(void) {
  __atomic_clear(&g_rulesLock, __ATOMIC_RELEASE);
}

static Rule *findRule(const char *owner, const char *name, const char *desc) {
  Rule *r = g_rules;
  while (r != NULL) {
    if (strcmp(r->owner, owner) == 0 && strcmp(r->name, name) == 0 &&
        (r->desc[0] == '\0' || strcmp(r->desc, desc) == 0)) {
      return r;
    }
    r = r->next;
  }
  return NULL;
}

/* ---------------------------------------------------------------------------------------------- */
/* Boxing / unboxing                                                                              */
/* ---------------------------------------------------------------------------------------------- */

static jobject boxFrom(JNIEnv *env, int kind, void *raw) {
  if (kind == K_VOID) return NULL;
  if (kind == K_REF) {
    jobject o = *(jobject *)raw;
    return o;
  }
  jvalue v;
  memset(&v, 0, sizeof(v));
  switch (kind) {
    case K_BOOL: v.z = (*(uint8_t *)raw ? JNI_TRUE : JNI_FALSE); break;
    case K_BYTE: v.b = (jbyte) * (int8_t *)raw; break;
    case K_CHAR: v.c = (jchar) * (uint16_t *)raw; break;
    case K_SHORT: v.s = (jshort) * (int16_t *)raw; break;
    case K_INT: v.i = (jint) * (int32_t *)raw; break;
    case K_LONG: v.j = (jlong) * (int64_t *)raw; break;
    case K_FLOAT: v.f = (jfloat) * (float *)raw; break;
    case K_DOUBLE: v.d = (jdouble) * (double *)raw; break;
    default: return NULL;
  }
  /* Call the box class's valueOf with the single argument. */
  jclass boxClass = g_ids.boxClass[kind];
  if (boxClass == NULL) return NULL;
  switch (kind) {
    case K_BOOL: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.z);
    case K_BYTE: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.b);
    case K_CHAR: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.c);
    case K_SHORT: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.s);
    case K_INT: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.i);
    case K_LONG: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.j);
    case K_FLOAT: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.f);
    case K_DOUBLE: return (*env)->CallStaticObjectMethod(env, boxClass, g_ids.boxValueOf[kind], v.d);
    default: return NULL;
  }
}

static void writeUnboxed(JNIEnv *env, int kind, jobject boxed, void *out) {
  if (kind == K_VOID) return;
  if (kind == K_REF) {
    *(jobject *)out = boxed;
    return;
  }
  if (boxed == NULL) {
    memset(out, 0, kind == K_LONG || kind == K_DOUBLE ? 8 : 4);
    return;
  }
  switch (kind) {
    case K_BOOL: *(jboolean *)out = (*env)->CallBooleanMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_BYTE: *(jbyte *)out = (*env)->CallByteMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_CHAR: *(jchar *)out = (*env)->CallCharMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_SHORT: *(jshort *)out = (*env)->CallShortMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_INT: *(jint *)out = (*env)->CallIntMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_LONG: *(jlong *)out = (*env)->CallLongMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_FLOAT: *(jfloat *)out = (*env)->CallFloatMethod(env, boxed, g_ids.unboxValue[kind]); break;
    case K_DOUBLE: *(jdouble *)out = (*env)->CallDoubleMethod(env, boxed, g_ids.unboxValue[kind]); break;
    default: break;
  }
}

/* ---------------------------------------------------------------------------------------------- */
/* The closure                                                                                    */
/* ---------------------------------------------------------------------------------------------- */

static jlong registryVersion(JNIEnv *env) {
  return (*env)->CallStaticLongMethod(env, g_ids.registryClass, g_ids.versionMid);
}

static jstring ensureJString(JNIEnv *env, volatile jstring *slot, const char *chars) {
  jstring current = *slot;
  if (current != NULL) return current;
  jstring created = (jstring)(*env)->NewGlobalRef(env, (*env)->NewStringUTF(env, chars));
  *slot = created;
  return created;
}

static jlong resolveRule(JNIEnv *env, Hook *h) {
  jstring owner = ensureJString(env, &h->owner, h->ownerChars);
  jstring name = ensureJString(env, &h->name, h->nameChars);
  jstring desc = ensureJString(env, &h->desc, h->descChars);
  return (*env)->CallStaticLongMethod(env, g_ids.registryClass, g_ids.bindMid, owner, name, desc);
}

static jobjectArray boxArguments(JNIEnv *env, Hook *h, void **args) {
  /* NewObjectArray needs the element type; a null element class is rejected by the VM. */
  jobjectArray out = (*env)->NewObjectArray(env, (jsize)h->argCount, g_ids.objectClass, NULL);
  if (out == NULL) return NULL;
  for (int i = 0; i < h->argCount; i++) {
    /* args[0] = JNIEnv*, args[1] = receiver; the method's arguments start at 2. */
    jobject boxed = boxFrom(env, h->argKinds[i], args[i + 2]);
    if (boxed != NULL) {
      (*env)->SetObjectArrayElement(env, out, (jsize)i, boxed);
      /* A reference argument's boxed value IS the caller's existing local ref; only a primitive's
         valueOf created a new one, and only that one is deleted. */
      if (h->argKinds[i] != K_REF) (*env)->DeleteLocalRef(env, boxed);
    }
  }
  return out;
}


/* The dispatcher runs on the caller's thread, inside the native method's frame. */
static void dispatcher(ffi_cif *cif, void *ret, void **args, void *user_data) {
  Hook *h = (Hook *)user_data;
  JNIEnv *env = NULL;
  /*
   * GetEnv can fail: a native method reached from a VM-internal call path (a stack-trace
   * construction, a class-loader parse) runs on a thread the VM did not enter through JNI, and
   * the call then has no JNIEnv. Calling through a null env segfaults at a near-zero address —
   * measured as an intermittent SIGSEGV in StackTraceElement.initStackTraceElements while a
   * collector attributed a finding. The original implementation is the only correct answer in
   * that state: nothing can be observed without a JNIEnv, and the method must still run.
   */
  if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_8) != JNI_OK || env == NULL) {
    ffi_call(&h->cif, FFI_FN(h->orig), ret, args);
    return;
  }
  jlong version = registryVersion(env);
  if (version != h->cachedGen) {
    h->cachedRuleId = resolveRule(env, h);
    h->cachedGen = version;
  }
  jlong id = h->cachedRuleId;
  if (id <= 0) {
    ffi_call(&h->cif, FFI_FN(h->orig), ret, args);
    return;
  }

  jobjectArray boxedArgs = boxArguments(env, h, args);
  jobject target = (jobject)args[1];
  jobject carried = (*env)->CallStaticObjectMethod(
      env, g_ids.registryClass, g_ids.enterMid, id,
      ensureJString(env, &h->owner, h->ownerChars),
      ensureJString(env, &h->name, h->nameChars),
      ensureJString(env, &h->desc, h->descChars), boxedArgs, target);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionDescribe(env);
    (*env)->ExceptionClear(env);
    carried = NULL;
  }
  if (boxedArgs != NULL) (*env)->DeleteLocalRef(env, boxedArgs);

  int skip = carried != NULL &&
             (*env)->CallStaticBooleanMethod(env, g_ids.registryClass, g_ids.isSkipMid, carried);

  jthrowable thrown = NULL;
  if (!skip) {
    ffi_call(&h->cif, FFI_FN(h->orig), ret, args);
    if ((*env)->ExceptionCheck(env)) {
      thrown = (*env)->ExceptionOccurred(env);
      (*env)->ExceptionClear(env);
    }
  }

  jobject boxedReturn = (!skip) ? boxFrom(env, h->retKind, ret) : NULL;
  jobjectArray replaced = (*env)->CallStaticObjectMethod(
      env, g_ids.registryClass, g_ids.exitMid, id, carried, boxedReturn, thrown);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionDescribe(env);
    (*env)->ExceptionClear(env);
    replaced = NULL;
  }

  if (replaced == NULL) {
    if (thrown != NULL) (*env)->Throw(env, thrown);
    return;
  }
  jthrowable outThrowable = (jthrowable)(*env)->GetObjectArrayElement(env, replaced, 0);
  jobject outValue = (*env)->GetObjectArrayElement(env, replaced, 1);
  if (outThrowable != NULL) {
    (*env)->Throw(env, outThrowable);
    return;
  }
  writeUnboxed(env, h->retKind, outValue, ret);
}

/* ---------------------------------------------------------------------------------------------- */
/* Bind handling                                                                                  */
/* ---------------------------------------------------------------------------------------------- */

static jboolean isOwnClass(const char *owner) {
  return owner != NULL && strncmp(owner, "com/github/cc11001100/weavergirl/", 34) == 0;
}

static void JNICALL onNativeMethodBind(jvmtiEnv *jvmti, JNIEnv *env, jthread thread,
                                       jmethodID method, void *address, void **newAddress) {
  if (g_disabled || env == NULL || newAddress == NULL) return;

  char *name = NULL, *desc = NULL, *sig = NULL;
  if ((*jvmti)->GetMethodName(jvmti, method, &name, &desc, &sig) != JVMTI_ERROR_NONE) return;
  if (name == NULL || desc == NULL) return;
  if (strcmp(name, "<clinit>") == 0 || strcmp(name, "<init>") == 0) return;

  jclass declaring = NULL;
  if ((*jvmti)->GetMethodDeclaringClass(jvmti, method, &declaring) != JVMTI_ERROR_NONE) return;
  char *classSig = NULL, *generic = NULL;
  if ((*jvmti)->GetClassSignature(jvmti, declaring, &classSig, &generic) != JVMTI_ERROR_NONE) return;
  if (classSig == NULL) return;

  char owner[512];
  size_t len = strlen(classSig);
  if (len >= 2 && classSig[0] == 'L' && classSig[len - 1] == ';') {
    size_t copy = len - 2;
    if (copy >= sizeof(owner)) copy = sizeof(owner) - 1;
    memcpy(owner, classSig + 1, copy);
    owner[copy] = '\0';
  } else {
    snprintf(owner, sizeof(owner), "%s", classSig);
  }
  if (isOwnClass(owner)) return;

  lockRules();
  Rule *rule = findRule(owner, name, desc);
  unlockRules();
  if (rule == NULL) return;   /* not requested: leave the VM's binding untouched */

  int kinds[64];
  int retKind = K_VOID;
  unsigned count = parseDescriptor(desc, kinds, 64, &retKind);
  if (count > 64) count = 64;

  Hook *h = (Hook *)calloc(1, sizeof(Hook));
  if (h == NULL) return;
  h->ownerChars = strdup(owner);
  h->nameChars = strdup(name);
  h->descChars = strdup(desc);
  h->orig = *newAddress;
  h->argCount = (int)count;
  h->retKind = retKind;
  h->cachedGen = -1;
  h->cachedRuleId = -1;

  /* The closure replaces the native entry point. HotSpot calls a native entry as a JNI function:
     (JNIEnv*, jclass|jobject, method args...). libffi builds the call frame from this cif, so it
     must be the JNI signature, and the original implementation is called through the same cif. */
  h->argTypes = (ffi_type **)calloc(count + 2, sizeof(ffi_type *));
  h->argKinds = (int *)calloc(count + 1, sizeof(int));
  h->argTypes[0] = &ffi_type_pointer;
  h->argTypes[1] = &ffi_type_pointer;
  for (unsigned i = 0; i < count; i++) {
    h->argKinds[i] = kinds[i];
    h->argTypes[i + 2] = ffiTypeOf(kinds[i]);
  }
  h->retType = (retKind == K_VOID) ? &ffi_type_void : ffiTypeOf(retKind);
  if (ffi_prep_cif(&h->cif, FFI_DEFAULT_ABI, count + 2, h->retType, h->argTypes) != FFI_OK) {
    free(h->ownerChars); free(h->nameChars); free(h->argTypes); free(h->argKinds); free(h);
    return;
  }
  h->closure = ffi_closure_alloc(sizeof(ffi_closure), &h->code);
  if (h->closure == NULL ||
      ffi_prep_closure_loc(h->closure, &h->cif, dispatcher, h, h->code) != FFI_OK) {
    if (h->closure) ffi_closure_free(h->closure);
    free(h->ownerChars); free(h->nameChars); free(h->argTypes); free(h->argKinds); free(h);
    return;
  }
  h->next = g_hooks;
  g_hooks = h;
  *newAddress = h->code;
}

/* ---------------------------------------------------------------------------------------------- */
/* JNI entry points                                                                               */
/* ---------------------------------------------------------------------------------------------- */

static void initIds(JNIEnv *env) {
  jclass registry = (*env)->FindClass(env, "com/github/cc11001100/weavergirl/weave/NativeHookRegistry");
  if (registry == NULL) return;
  g_ids.registryClass = (jclass)(*env)->NewGlobalRef(env, registry);
  g_ids.enterMid = (*env)->GetStaticMethodID(env, registry, "enter",
      "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
  g_ids.exitMid = (*env)->GetStaticMethodID(env, registry, "exit",
      "(JLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Throwable;)[Ljava/lang/Object;");
  g_ids.versionMid = (*env)->GetStaticMethodID(env, registry, "version", "()J");
  g_ids.bindMid = (*env)->GetStaticMethodID(env, registry, "bind",
      "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)J");
  g_ids.isSkipMid = (*env)->GetStaticMethodID(env, registry, "isSkip", "(Ljava/lang/Object;)Z");
  jclass objectClass = (*env)->FindClass(env, "java/lang/Object");
  if (objectClass == NULL) return;
  g_ids.objectClass = (jclass)(*env)->NewGlobalRef(env, objectClass);

  const char *boxNames[] = {NULL, "java/lang/Boolean", "java/lang/Byte", "java/lang/Character",
                            "java/lang/Short", "java/lang/Integer", "java/lang/Long",
                            "java/lang/Float", "java/lang/Double", NULL};
  const char *valueOfSigs[] = {NULL, "(Z)Ljava/lang/Boolean;", "(B)Ljava/lang/Byte;",
                               "(C)Ljava/lang/Character;", "(S)Ljava/lang/Short;",
                               "(I)Ljava/lang/Integer;", "(J)Ljava/lang/Long;",
                               "(F)Ljava/lang/Float;", "(D)Ljava/lang/Double;", NULL};
  const char *unboxNames[] = {NULL, "booleanValue", "byteValue", "charValue", "shortValue",
                              "intValue", "longValue", "floatValue", "doubleValue", NULL};
  const char *unboxSigs[] = {NULL, "()Z", "()B", "()C", "()S", "()I", "()J", "()F", "()D", NULL};
  for (int k = K_BOOL; k <= K_DOUBLE; k++) {
    jclass c = (*env)->FindClass(env, boxNames[k]);
    if (c == NULL) return;
    g_ids.boxClass[k] = (jclass)(*env)->NewGlobalRef(env, c);
    g_ids.boxValueOf[k] = (*env)->GetStaticMethodID(env, c, "valueOf", valueOfSigs[k]);
    g_ids.unboxValue[k] = (*env)->GetMethodID(env, c, unboxNames[k], unboxSigs[k]);
  }
}

JNIEXPORT void JNICALL Java_com_github_cc11001100_weavergirl_weave_nativehook_NativeBridge_addRule
    (JNIEnv *env, jclass cls, jstring owner, jstring name, jstring desc) {
  const char *o = (*env)->GetStringUTFChars(env, owner, NULL);
  const char *n = (*env)->GetStringUTFChars(env, name, NULL);
  const char *d = (*env)->GetStringUTFChars(env, desc, NULL);
  lockRules();
  Rule *r = (Rule *)calloc(1, sizeof(Rule));
  if (r != NULL) {
    r->owner = strdup(o);
    r->name = strdup(n);
    r->desc = strdup(d);
    r->next = g_rules;
    g_rules = r;
  }
  unlockRules();
  (*env)->ReleaseStringUTFChars(env, owner, o);
  (*env)->ReleaseStringUTFChars(env, name, n);
  (*env)->ReleaseStringUTFChars(env, desc, d);
}

JNIEXPORT void JNICALL Java_com_github_cc11001100_weavergirl_weave_nativehook_NativeBridge_clearRules
    (JNIEnv *env, jclass cls) {
  lockRules();
  Rule *r = g_rules;
  g_rules = NULL;
  unlockRules();
  while (r != NULL) {
    Rule *next = r->next;
    free(r->owner); free(r->name); free(r->desc); free(r);
    r = next;
  }
}

JNIEXPORT jboolean JNICALL Java_com_github_cc11001100_weavergirl_weave_nativehook_NativeBridge_isSupported0
    (JNIEnv *env, jclass cls) {
  return g_jvmti != NULL && g_ids.registryClass != NULL;
}

JNIEXPORT void JNICALL Java_com_github_cc11001100_weavergirl_weave_nativehook_NativeBridge_setDisabled
    (JNIEnv *env, jclass cls, jboolean disabled) {
  g_disabled = disabled;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  g_vm = vm;
  JNIEnv *env;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8) != JNI_OK) return JNI_ERR;
  initIds(env);
  if (g_ids.registryClass == NULL) return JNI_ERR;

  jvmtiEnv *jvmti = NULL;
  if ((*vm)->GetEnv(vm, (void **)&jvmti, JVMTI_VERSION_1_2) != JNI_OK || jvmti == NULL) {
    /* No JVMTI: the layer reports itself unsupported and the Java side stays invisible. */
    return JNI_VERSION_1_8;
  }
  g_jvmti = jvmti;
  jvmtiCapabilities caps;
  memset(&caps, 0, sizeof(caps));
  caps.can_generate_native_method_bind_events = 1;
  (*jvmti)->AddCapabilities(jvmti, &caps);
  jvmtiEventCallbacks callbacks;
  memset(&callbacks, 0, sizeof(callbacks));
  callbacks.NativeMethodBind = &onNativeMethodBind;
  (*jvmti)->SetEventCallbacks(jvmti, &callbacks, sizeof(callbacks));
  (*jvmti)->SetEventNotificationMode(jvmti, JVMTI_ENABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL);
  return JNI_VERSION_1_8;
}
