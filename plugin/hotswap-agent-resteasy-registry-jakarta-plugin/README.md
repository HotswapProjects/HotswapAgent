[ResteasyRegistry Jakarta plugin](https://resteasy.dev/)
===========================================

The [ResteasyRegistry plugin](../hotswap-agent-resteasy-registry-plugin/README.md) for RESTEasy 6 with Jakarta REST
(`jakarta.ws.rs`), e.g. in WildFly. After the redefinition of a resource class or of an interface with JAX-RS annotations,
its methods are registered again in the ResourceMethodRegistry: new methods and changed paths work without a redeployment.

This plugin does not handle jakarta.ws.rs.ext.* annotations like @Provider

#### Implementation notes:

A resource keeps its resource factory, so that CDI beans and EJBs are still created by the container. Views of EJBs and Weld
proxies, whose classes are redefined together with the resource class, are ignored.
