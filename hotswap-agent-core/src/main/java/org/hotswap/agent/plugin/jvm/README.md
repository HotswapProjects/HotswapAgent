AnonymousClassPatch
====================
This is a patch to resolve issues with anonymous classes hotswap.

If you reload a class MyClass with two anonymous classes, class names MyClass$1, MyClass$2 are created
in the order as anonymous class appears in the source code.
After anonymous class insertion/deletion the indexes are shifted producing not compatible hot swap
(change of superclass).

This patch will create class state info before the change (from current ClassLoader via reflection) and
after the change (from filesystem using javassist) find all compatible transitions.

Known issues
---------------
For correct plugin functionality the modified class file must be uploaded to destination classloader before
redefinition is processed. It is no problem if application shares the same directory with target folder of
IDE compiler. But it can be problem if someone debug application inside servlet container. In that case
application should publish modified classes before the redefinition is called via debugger. It can't be
alway accomplished by IDE settingis, in that cases it is better to disable this plugin at all.

Example
-------
For example if you exchange order the anonymous class appears in the source code, Transition may
produce something like:

* MyClass$1 -> MyClass$2
* MyClass$2 -> MyClass$3
* MyClass$3 -> MyClass$1


Then the transformation will behave:

* When the class MyClass$1 is hot swapped, the bytecode from MyClass$2 is returned (and renamed to MyClass$1)
* When the class MyClass$2 is hot swapped, the bytecode from MyClass$3 is returned (and renamed to MyClass$2)
* When the class MyClass$3 is hot swapped, the bytecode from MyClass$1 is returned (and renamed to MyClass$3)
* When the class MyClass is hot swapped, all occurences of MyClass$1 are exchanged for MyClass$3
                          , all occurences of MyClass$2 are exchanged for MyClass$1
                          , all occurences of MyClass$3 are exchanged for MyClass$2


Incompatible changes
----------------------
Swap may produce  not compatible change. Consider existing MyClass$1 and MyClass$2, then MyClass$1
is removed. Then hotswap is called only on MyClass$1, which contains different class to MyClass$2. Then
MyClass$1 is on hotswap replaced with empty implementation and new class MyClass$1000 is created to
contain code from the new MyClass$1 (class compatible with old MyClass$2). Note that because this is not
a true hotswap, old existing instances of MyClass$1 are updated to an empty class, not the new one.
When calling a method on this class, AbstractErrorMethod is thrown (this should be replaced to some
more clear error in the future).

ClassInit
====================
Initialize new static members. When a class is redefined, DCEVM copies values from all surviving static members
to the new class, but it leaves all new static members uninitialized. That applies to enumerations as well. ClassInit
plugin fixes this issue. After redefinition all surviving static values are kept and initialization is done
only for new static members. After redefinition of an enumeration all surviving enumeration values are kept,
so surviving enumeration value Enum.X' is identical to value before redefinition Enum.X (see the exception below).

Known issues
---------------
Ordinal values of a redefined enumeration value X'.ordinal() values can be different than original one

    X.ordinal() != X'.ordinal()

* Enumeration values keep their identity only when values are appended or removed at the end, otherwise all are created
  again.
* With the default settings, adding a field runs the whole `<clinit>` again and only leaves out assignments to surviving
  fields. Side effects are repeated, e.g. `static { CODES.add("C"); }` adds "C" twice.
* Changes of constants (`static final int MAX = 10`) are not reported. The field keeps the old value, recompiled code uses
  the new one.
* Fields of a class loaded but not used yet may be reported needlessly or initialized twice.

Changed initializers
--------------------

    static List<String> CODES = new ArrayList<>(List.of("A", "B"));        // before
    static List<String> CODES = new ArrayList<>(List.of("A", "B", "C"));   // after

The property `classInit.staticFields` sets what happens to a surviving field like this:

* `new` (default) - it keeps its value, a message is logged.
* `changed` - it is initialized again, the state it had is lost. Code of unchanged fields does not run.
* `all` - all static fields of the class are initialized on every redefinition, side effects are repeated.

Enumeration values are not created again by `changed` and `all`, except as described above.

`changed` keeps the value and logs a message when it is not safe to initialize the field alone:

* its code is not a single assignment (loop, `if`, `try`, local variable, `a = b = value`),
* a `static {}` block changed,
* a `static {}` block uses the field, or it uses the class (its method, nested class or lambda), so that it might have
  changed the field,
* the initializer was removed.

Fields computed from a reinitialized field keep their values as well, the message names them.

The change is recognized in classes loaded from a directory after the agent was started, and in other classes since their
second redefinition. A change in a method called by the initializer is not recognized.

#### Choosing a policy per class

To reset a cache on every reload and rerun changed initializers in a configuration package, put these rules
in `hotswap-agent.properties`:

```properties
classInit.staticFields=new
classInit.staticFields.changed=com.example.config.*
classInit.staticFields.all=com.example.Cache,com.example.Registry
classInit.staticFields.new=com.example.config.SessionState
```

Each list accepts comma-separated binary class names (such as `com.example.Outer$Inner`) and prefixes ending
in `*`. A prefix matches subpackages and nested classes too. An exact name wins, then the longest matching
prefix, then the local `classInit.staticFields` default. Only if none of these matches does the agent
consult the configuration of the nearest parent class loader, e.g. the one of an EAR for its WAR. For example,
an application setting `classInit.staticFields=all` overrides a parent rule for `com.example.*`. With no applicable
setting the mode is `new`. If the same pattern occurs in multiple lists in one configuration, the agent logs a warning
and uses the first match in the order `new`, `changed`, `all`.

To change the policy at runtime, invoke `setStaticFieldPolicy("com.example.Cache", "changed")` on
`org.hotswap.agent:type=HotswapAgent` **before** compiling or saving the class. The override applies across
class loaders until you call `clearStaticFieldPolicy("com.example.Cache")` or restart the JVM. Setting the
same pattern replaces its mode. Matching JMX overrides take precedence over all file rules and use the same
exact-name and longest-prefix order. Clearing removes only the supplied pattern.

The read-only JMX attribute `StaticFieldPolicies` lists the active overrides as a map from pattern to mode.
Wait for a completed reload report containing the class before clearing an override. Saving the file can
return before compilation or transformation starts, so clearing the rule immediately may remove it too soon.

The agent selects the mode during transformation. If a second redefinition replaces the initializer while
the first one is still queued, the latest initializer uses the stronger of the two modes
(`all` > `changed` > `new`) and runs once for both. For example, clearing `changed` before a second,
method-only edit still lets the pending field change take effect. This does not change the stored rules. The reload
report records the effective mode in `staticFields.mode` when it reports static field changes.

#### Implementation notes:
Content of '<clinit>' method is copied to '$$ha$clinit'. Assignment to surviving members are removed using javassist.
'$$ha$clinit' method is called after class is redefined in JVM: when JBR reports the redefinition finished, otherwise
after timeout (150ms).

Versions of `<clinit>` are compared by digests of its statements, see `StaticInitializer`. The digests are updated only after
a successful redefinition, see `RedefinitionCounter`. JBR allows `$$ha$clinit` to write `static final` fields, compiled methods
use the new values.
