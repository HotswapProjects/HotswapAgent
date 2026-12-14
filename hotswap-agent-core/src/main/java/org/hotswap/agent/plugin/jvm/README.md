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

#### Implementation notes:
Content of '<clinit>' method is copied to '$$ha$clinit'. Assignment to surviving members are removed using javassist.
'$$ha$clinit' method is called after class is redefined in JVM: when JBR reports the redefinition finished, otherwise
after timeout (150ms).

Versions of `<clinit>` are compared by digests of its statements, see `StaticInitializer`. The digests are updated only after
a successful redefinition, see `RedefinitionCounter`. JBR allows `$$ha$clinit` to write `static final` fields, compiled methods
use the new values.

InstanceInit
====================
Initialize new instance fields of existing instances. When a field is added to a class, or its type changes between a
primitive type and another type, DCEVM leaves it `0`, `false` or `null` in the instances which exist already, their
constructors do not run again.
InstanceInit gives the field the value of its initializer if the initializer is a constant:

    int count = 10;
    long id = 1234567890123L;
    String name = "abc";        // the same interned instance as in a new object
    Integer boxed = 1000;       // Integer.valueOf(1000), like in a new object
    Object o = "abc";           // a String or a box into a supertype
    Number n = 10L;
    Color color = Color.RED;    // an enum constant
    Class<?> type = Foo.class;  // a class literal, also int.class and String[].class

Supported are:

* primitive types,
* `String` and its supertypes (`Object`, `CharSequence`, `Comparable`, `Serializable`, `Constable`, `ConstantDesc`)
  initialized by a `String` constant,
* the boxes of primitive types (`Integer`, `Long`, `Character`, ...) and their supertypes (`Object`, `Number`,
  `Comparable`, `Serializable`, `Constable`, `ConstantDesc`) initialized by a boxed constant,
* an enum type initialized by its constant, if the field type is the enum itself,
* `Class` initialized by a class literal.

All existing instances get the same object, which is what a new instance gets as well.
The value must be the same in all constructors which do not call another constructor of the class (`this(...)`), which
is true of a field initializer. The first assignment of the field in a constructor counts, and only if it runs on every
path to the end of the constructor: `if (b) { x = 10; }` and an assignment in a loop or in a `try` block are not used.
When the constructor assigns the field again later, the first assignment counts.

Known issues
---------------
* Requires JBR which supports the initial values of new fields. On another JVM the fields stay empty, nothing else
  changes.
* A field whose type changes from a reference type to another reference type (`String` to `Integer`) keeps the old
  reference if it is an instance of the new type, otherwise it is `null`. The initializer is not used.
* `Object o = Color.RED;`, `Comparable<Color> c = Color.RED;` and `Object o = Foo.class;` are not supported, the field
  stays `null`. Neither are other static fields: `List<String> list = Collections.EMPTY_LIST;`.
* Other initializers are not run, the field stays empty: `List<String> list = new ArrayList<>();`,
  `int n = compute();`, `int n = a + b;` (unless the compiler folds it into a constant), a value of a constructor
  parameter or a value differing between constructors.
* The code of the constructors is not run, so state computed from the field (another field, a registration, ...) is not
  updated.

#### Implementation notes:
For each new field initialized by a constant, the plugin adds a static field `$$ha$fld_init$<name>` with a
`ConstantValue` attribute to the new version of the class:

    private static final synthetic int $$ha$fld_init$count = 10;

The type of the field is the type of the new field, the primitive type of the box for a boxed value (`int` for
`Integer`, `long` for `Number n = 10L`) and `String` for an enum constant (its name) and a class literal (the internal
class name, `java/lang/String`, `[I`, or the primitive type name, `int`). JBR stores the value into the new field of
each instance when it updates the instances to the new layout: boxed values are created by `valueOf()`, the enum and
the class are resolved by the loader of the class. Zero primitive values are left out, the field is zero anyway. The static fields stay in the class until the next
redefinition, which removes them.
