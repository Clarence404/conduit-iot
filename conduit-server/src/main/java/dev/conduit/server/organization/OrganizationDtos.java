package dev.conduit.server.organization;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;

/** 组织模型接口的请求与响应。 */
public final class OrganizationDtos {
    private OrganizationDtos() {
    }

    public static final String CODE = "^[a-z][a-z0-9-]{1,31}$";
    public static final String STATUS = "ACTIVE|DISABLED";

    public record SaveCustomerRequest(@NotBlank(message = "{validation.notBlank}") @Pattern(regexp = CODE, message = "{validation.orgCode}") String code,
                                      @NotBlank(message = "{validation.notBlank}") @Size(max = 128, message = "{validation.length128}") String name,
                                      @NotBlank(message = "{validation.notBlank}") @Pattern(regexp = STATUS, message = "{validation.orgStatus}") String status) {
    }

    public record CustomerView(String code, String name, String status, OffsetDateTime createdAt, java.util.Set<String> permissions) {
        static CustomerView of(Customer value) {
            return new CustomerView(value.getCode(), value.getName(), value.getStatus(), value.getCreatedAt(), dev.conduit.server.authorization.AuthorizationContext.permissions(null,null));
        }
    }

    public record SaveProjectRequest(@NotBlank(message = "{validation.notBlank}") @Pattern(regexp = CODE, message = "{validation.orgCode}") String code,
                                     @NotBlank(message = "{validation.notBlank}") @Size(max = 128, message = "{validation.length128}") String name,
                                     @Pattern(regexp = CODE, message = "{validation.orgCode}") String customerCode,
                                     @NotBlank(message = "{validation.notBlank}") @Pattern(regexp = STATUS, message = "{validation.orgStatus}") String status) {
    }

    public record ProjectView(String code, String name, String customerCode, String status, boolean systemDefault,
                              OffsetDateTime createdAt, java.util.Set<String> permissions) {
    }

    public record SaveSiteRequest(@NotBlank(message = "{validation.notBlank}") @Pattern(regexp = CODE, message = "{validation.orgCode}") String code,
                                  @NotBlank(message = "{validation.notBlank}") @Size(max = 128, message = "{validation.length128}") String name,
                                  @NotBlank(message = "{validation.notBlank}") @Pattern(regexp = CODE, message = "{validation.orgCode}") String projectCode,
                                  @NotBlank(message = "{validation.notBlank}") @Size(max = 64, message = "{validation.length64}") String timezone,
                                  @NotBlank(message = "{validation.notBlank}") @Pattern(regexp = STATUS, message = "{validation.orgStatus}") String status) {
    }

    public record SiteView(String code, String name, String projectCode, String timezone, String status,
                           boolean systemDefault, OffsetDateTime createdAt, java.util.Set<String> permissions) {
    }

    public record SaveAssetRequest(@NotBlank(message = "{validation.notBlank}") @Pattern(regexp = CODE, message = "{validation.orgCode}") String code,
                                   @NotBlank(message = "{validation.notBlank}") @Size(max = 128, message = "{validation.length128}") String name,
                                   @NotBlank(message = "{validation.notBlank}") @Pattern(regexp = CODE, message = "{validation.orgCode}") String siteCode,
                                   @Pattern(regexp = CODE, message = "{validation.orgCode}") String parentCode,
                                   @Size(max = 64, message = "{validation.length64}") String type,
                                   @NotBlank(message = "{validation.notBlank}") @Pattern(regexp = STATUS, message = "{validation.orgStatus}") String status) {
    }

    public record AssetView(String code, String name, String siteCode, String parentCode, String type, String status,
                            OffsetDateTime createdAt, java.util.Set<String> permissions) {
    }
}
