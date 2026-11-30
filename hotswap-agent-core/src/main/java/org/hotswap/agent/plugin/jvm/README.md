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

* An enumeration value keeps its identity only when values are appended or removed at the end. When the order changes,
  or a value is replaced with another one, all values are created again.
* When a field is added, the whole `<clinit>` runs again, only assignments to surviving fields are left out. Side effects
  of `static {}` blocks and of the initializers of surviving fields are repeated, e.g. `static { CODES.add("C"); }`
  adds "C" for the second time.
* `static final` fields of a primitive type or String initialized with a constant expression are not in `<clinit>`. After
  redefinition the field itself keeps its old value (DCEVM copies it), but the code using it contains the new value:
  javac copies constants to the classes using them. Only the recompiled and redefined classes use the new one.
  A change of a constant is not reported.

Changed initializers
--------------------
The plugin compares `<clinit>` of the new version of a class with the previous one. If the initializer of a surviving
field changed, or a `static {}` block did, a message is logged (one line per class, level RELOAD) that the fields were
not reinitialized and restart is recommended. Nothing is logged when only fields were added or removed, or `<clinit>` did
not change. What to do with the changed fields is set by the property `classInit.staticFields`:

* `new` (default) - they keep their values, only the message is logged.
* `changed` - surviving fields with a changed initializer are initialized, and the code of the other fields does not run
  at all. Nothing is initialized, and restart is recommended, when code that cannot be assigned to a field changed.
  Neither is a field used in such code, or any field if such code uses the class itself (calls its method, its nested
  class, `Foo.class`, a lambda), even if the code did not change: initialized alone, the field could lose what the code did
  with it. The initializer of a field that reads a reinitialized one is not run, the message names such fields. When
  the initializer was removed, the field keeps its value. `static {}` blocks do not run again when a field is added,
  unless they write to it or use added fields only.
* `all` - all static fields are initialized on every redefinition and all the code of `<clinit>` runs, whether it changed or
  not.

With `changed` and `all`, enumeration constants are added, removed and reordered as described above, and the constructors
of the kept ones do not run again. Only when the constants changed, `changed` runs the static blocks of the enumeration
as well, e.g. to fill a map of the constants.

A class that is loaded but not initialized yet is initialized by the JVM first, its fields may then be initialized twice.

#### static final fields and JIT
JBR allows `$$ha$clinit` to write `static final` fields. A field written outside of `<clinit>` is not taken for a constant by
the JIT (see `has_initialized_final_update` in HotSpot), and all compiled code is flushed by the redefinition, so compiled
methods use the new value (tested with JBR 25).

`<clinit>` is cut to statements. A statement that evaluates an expression and stores it to one static field is
the initializer of the field. Other code (side effects, loops, `if`, `try`, local variables, `a = b = value`) cannot be
assigned to a field and is compared as it is. The comparison resolves the constant pool and compares the bodies of
lambdas and other synthetic methods instead of their numbered names. Methods called by an initializer are not compared,
and neither are the numbers of anonymous classes, the bodies of which are redefined on their own.

The previous `<clinit>` is known for classes loaded from a directory after the agent was started and for all classes once
redefined. Otherwise nothing is reported. Only digests are kept, for each class loader weakly. They are replaced after
the new version of the class is found in the JVM, so a rejected redefinition does not change them. The version is in the
annotation `@ClassInitVersion` of the method `$$ha$clinit`. If the new version has no `<clinit>`, it has no such method;
when a debugger redefines the class, it is then not known if the redefinition succeeded, and the digests are discarded.

#### Implementation notes:
Content of '<clinit>' method is copied to '$$ha$clinit'. Assignment to surviving members are removed using javassist.
'$$ha$clinit' method is called after class is redefined in JVM: when JBR reports the redefinition finished, otherwise
after timeout (150ms).
