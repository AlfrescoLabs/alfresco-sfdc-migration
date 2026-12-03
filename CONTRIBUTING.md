### Contributing
Thanks for your interest in contributing to this project!

The following is a set of guidelines for contributing to this library. Most of them will make the life of the reviewer easier and therefore decrease the time required for the patch be included in the next version.

The project uses spotless (https://github.com/diffplug/spotless) with Google Java Format (https://github.com/google/google-java-format) to format code and Apache RAT (https://creadur.apache.org/rat/apache-rat-plugin/) to validate license headers.

Before you make a commit run `mvn verify` to check the modified files.

#### Code Quality
As stated above, this project uses `spotless` to ensure code quality. 
The code style definition is taken from the Google Java Format.  

To check code-style violations you can use:
```bash
mvn spotless:check
```
To reformat files you can use:
```bash
mvn spotless:apply
```

#### Guidelines and Reporting Issues
Because this project exists as part of Alfresco Content Services ecosystem, the guidelines that apply to other Alfresco projects also apply here.

You can report an issue in the [alfresco-sfdc-migration projects GitHub Repo](https://github.com/AlfrescoLabs/alfresco-sfdc-migration/issues).
