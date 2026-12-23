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
InstanceInit runs the initializer of the field on the existing instances:

    int count = 10;
    String name = "abc";                     // the same interned instance as in a new object
    Integer boxed = 1000;                    // Integer.valueOf(1000), like in a new object
    Color color = Color.RED;                 // an enum constant
    Class<?> type = Foo.class;
    List<String> list = new ArrayList<>();   // a new list for each instance
    int id = ++counter;                      // side effects run once for each instance
    int twice = count * 2;                   // other fields, in the order of the code
    Listener listener = register(this);

The initializer is a statement `this.field = expression;` in the constructor, which:

* is the first assignment of the field and runs on every path to the end of the constructor: `if (b) { x = 10; }` and
  an assignment in a loop or in a `try` block are not used,
* is after the call of the super constructor and the same in all constructors which do not call `this(...)`, which is
  true of a field initializer and of an instance initializer block,
* uses no local variable or constructor parameter, only `this`, writes no other instance field, assigns the field of
  `this`, not of another object (`this.peer.field = ...`), has no `try` and no jump leaves it or enters it,
* does not read a new field which the constructor assigned before and which is not initialized:
  `this.repo = repo; this.helper = new Helper(this.repo);` leaves both fields `null`, not a helper holding `null`.
  A field assigned the default value counts as initialized.

When the constructor assigns the field again later, the first assignment counts. The initializers of a superclass run
before those of its subclass.

Known issues
---------------
* Requires JBR which reports the instances to initialize (extension `HOTSWAP_INSTANCE_INIT`). On another JVM the fields
  stay empty, nothing else changes.
* The fields are initialized after the redefinition, once the static initializers of ClassInit have run. Until then
  other threads see them empty.
* A field whose type changes from a reference type to another reference type (`String` to `Integer`) keeps the old
  reference if it is an instance of the new type, otherwise it is `null`. The initializer is not used.
* Not initialized are a value of a constructor parameter or a local variable, a value differing between constructors and
  an assignment in a branch, a loop or a `try` block.
* The rest of the code of the constructors is not run, so state computed from the field in the constructor (another
  field, a registration, ...) is not updated.
* When a class is redefined twice before the fields are initialized, the instances get the fields new in the last
  redefinition only, each instance once.

#### Implementation notes:
The new fields of a primitive, class or array type with such an initializer get the method `$$ha$init`. It is a private
synthetic method with the code of these statements copied from the first constructor calling the super constructor, at
their positions, the rest of the code is replaced with `nop`s:

    private synthetic void $$ha$init() {
        list = new ArrayList<>();
        id = ++counter;
    }

JBR allows `$$ha$init` to write a `final` instance field, as it allows `$$ha$clinit` to write a `static final` field.
An initializer assigning the default value (`null`, `0`, `false`) is left out, the field has it anyway. A class without
such fields gets no method, nor does a class declaring a method `$$ha$init()` itself.

JBR with the extension `HOTSWAP_INSTANCE_INIT` records the instances it updates to the new layout of a redefined class
declaring `$$ha$init`, instances of subclasses included. The JBR listener of the agent takes them by
`Hotswap.takeInstancesToInitialize()` when the redefinition finishes and schedules `InstanceInitCommand`, which waits for
the static initializers of `ClassInitPlugin` and then calls `$$ha$init` on each instance, the method of a superclass
first. The instances of several redefinitions taken before the command runs are merged, so that each instance is
initialized once by the current `$$ha$init`. An exception thrown by the method is logged and the other instances are
initialized.
