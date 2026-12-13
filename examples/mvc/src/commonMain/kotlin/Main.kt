import model.Role
import model.RoleTable
import model.User
import model.UserRole
import model.UserRoleTable
import model.UserTable
import neton.application.Neton
import neton.http.http
import neton.database.database

fun main(args: Array<String>) {
    Neton.run(args) {
        http {
            port = 8081
        }
        database { }
        onStart {
            UserTable.ensureTable()
            RoleTable.ensureTable()
            UserRoleTable.ensureTable()
        }
    }
}
