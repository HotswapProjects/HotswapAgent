MyBatis plugin
================

Reloads the MyBatis configuration and mapper XML files when they change, also with MyBatis-Spring.

#### Mapper XML files read without a file
Some mappers are read from a stream that has no file:
- a mapper in a jar, e.g. in the jar of another module of the project,
- on Tomcat, a mapper of the configuration file or next to its mapper interface: the class loader of a web
  application returns the resources from its cache.

Such a mapper is reloaded when a watched file with the same path in the class path, e.g. `mapper/UserMapper.xml`,
changes. On Tomcat this is the file in `WEB-INF/classes`. For a jar, add the directory of the module to
`watchResources` or `extraClasspath`:

    watchResources=/path/to/dao-module/src/main/resources

Without MyBatis-Spring, the MyBatis configuration file itself must be a file, not in a jar: the mappers are read
again when the configuration is.
